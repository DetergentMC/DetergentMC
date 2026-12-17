package io.detergentmc.core.bridge;

import io.detergentmc.api.BlockPos;
import io.detergentmc.api.BlockType;
import io.detergentmc.api.EntityType;
import io.detergentmc.api.GameMode;
import io.detergentmc.api.ItemStack;
import io.detergentmc.api.Location;
import io.detergentmc.api.Weather;
import io.detergentmc.api.content.ContentResult;
import io.detergentmc.api.content.ContentSupport;
import io.detergentmc.api.content.CustomBlock;
import io.detergentmc.api.content.CustomItem;
import io.detergentmc.api.content.CustomMob;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * API操作をバニラコンソールコマンドへ翻訳する。コマンド構文の
 * バージョン差はここで吸収し、API表面は版非依存に保つ。
 *
 * <p>通常APIは吸収できない版で UnsupportedOperationException を投げ、
 * 効かないコマンドを黙って送らない。一方カスタムコンテンツ操作
 * （giveCustomItem / placeCustomBlock / summonCustomMob）は
 * 1.0.0〜26.2の全バージョンで成立させるため例外を投げず、
 * その版で使える最大限の手段へフォールバックして再現度を
 * {@link ContentResult} で返す（docs/CONTENT.md）。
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
        return ContentSupport.atLeast(minecraftVersion, version);
    }

    static int compare(String a, String b) {
        return ContentSupport.compare(a, b);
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

    /**
     * カスタムコンテンツ用。ディメンション指定ができない版
     * （1.16未満でネザー/エンド指定）では null を返し、
     * 呼び出し側は UNSUPPORTED にする（間違った場所へ置かない）。
     */
    private String contentDimensionPrefix(String world) {
        if (world == null || Location.OVERWORLD.equals(world)) {
            return "";
        }
        return atLeast("1.16") ? "execute in " + world + " run " : null;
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

    // ---- カスタムコンテンツ（docs/CONTENT.md、全バージョン対応） ----

    /** コマンド文字列と、版による再現度の結果の組。 */
    public record ContentCommand(List<String> commands, ContentResult result) {
    }

    private String jsonText(String text) {
        return "{\"text\":\"" + VanillaPlayer.escapeJson(text) + "\"}";
    }

    /** 1.13未満の平文NBT文字列用エスケープ。 */
    private static String escapePlain(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * カスタムアイテムの give。全バージョンで成立する。
     * 1.21.4以降: item_model部品。1.20.5〜1.21.3: custom_model_data部品。
     * 1.14〜1.20.4: CustomModelData NBT。1.9〜1.13.2: 耐久値モデル
     * override（器に耐久が必要）。1.7.2〜1.8.9: 名前/lore/染色/光沢。
     * 1.7.2未満: 数値IDのみ。ベースが無い版は代替へ差し替える。
     */
    public ContentCommand giveCustomItem(String player, CustomItem item, int amount) {
        LegacyIds.ItemBase itemBase = LegacyIds.resolveItemBase(
                item.baseMaterialId(), item.fallbackBaseMaterialId(),
                minecraftVersion);
        LegacyIds.ResolvedMaterial resolved = itemBase.resolved();
        boolean carrier = itemBase.carrier();
        String baseId = "minecraft:" + resolved.id();
        StringBuilder cmd = new StringBuilder("give ").append(player).append(' ');
        ContentResult result;
        if (atLeast("1.21.4")) {
            cmd.append(baseId).append("[minecraft:item_model='")
                    .append(item.modelId()).append('\'');
            appendNameLoreComponents(cmd, item);
            appendGlintDyeComponents(cmd, item, resolved);
            cmd.append(']');
            result = ContentResult.FULL;
        } else if (atLeast("1.20.5")) {
            cmd.append(baseId).append("[minecraft:custom_model_data=")
                    .append(item.customModelData());
            appendNameLoreComponents(cmd, item);
            appendGlintDyeComponents(cmd, item, resolved);
            cmd.append(']');
            result = ContentResult.FULL;
        } else if (atLeast("1.14")) {
            cmd.append(baseId).append("{CustomModelData:")
                    .append(item.customModelData());
            String display = displayNbt(item, resolved, true);
            if (display != null) {
                cmd.append(',').append(display);
            }
            appendGlintNbt(cmd, item);
            cmd.append('}');
            result = ContentResult.FULL;
        } else if (atLeast("1.13")) {
            // 1.13〜1.13.2: 耐久値モデルoverride or 名前のみ
            List<String> nbt = new ArrayList<>();
            if (resolved.damageable()) {
                nbt.add("Damage:" + LegacyIds.damageValueFor(
                        item.customModelData(), resolved.entry().durability()));
                nbt.add("Unbreakable:1b");
                result = ContentResult.DAMAGE_MODEL;
            } else {
                result = hasMeta(item, resolved)
                        ? ContentResult.NAME_ONLY : ContentResult.BASE_ONLY;
            }
            String display = displayNbt(item, resolved, true);
            if (display != null) {
                nbt.add(display);
            }
            String glint = glintNbt(item);
            if (glint != null) {
                nbt.add(glint);
            }
            cmd.append(baseId);
            if (!nbt.isEmpty()) {
                cmd.append('{').append(String.join(",", nbt)).append('}');
            }
        } else if (atLeast("1.7.2")) {
            // 1.7.2〜1.12.2: give <player> <名前ID> <個数> <データ値> [NBT]
            String legacyName = resolved.entry() != null
                    ? resolved.entry().legacyName() : resolved.id();
            int data = resolved.data();
            List<String> nbt = new ArrayList<>();
            if (atLeast("1.9") && resolved.damageable()) {
                data = LegacyIds.damageValueFor(
                        item.customModelData(), resolved.entry().durability());
                nbt.add("Unbreakable:1");
                result = ContentResult.DAMAGE_MODEL;
            } else {
                result = hasMeta(item, resolved)
                        ? ContentResult.NAME_ONLY : ContentResult.BASE_ONLY;
            }
            String display = displayNbt(item, resolved, false);
            if (display != null) {
                nbt.add(display);
            }
            String glint = glintNbt(item);
            if (glint != null) {
                nbt.add(glint);
            }
            cmd.append("minecraft:").append(legacyName)
                    .append(' ').append(amount).append(' ').append(data);
            if (!nbt.isEmpty()) {
                cmd.append(" {").append(String.join(",", nbt)).append('}');
            }
            return finishGive(cmd, result, resolved, carrier);
        } else {
            // 1.7.2未満: 数値IDのみ（名前もNBTも付けられない）
            int numericId = resolved.entry() != null
                    && resolved.entry().numericId() >= 0
                    ? resolved.entry().numericId() : 339;
            cmd.append(numericId).append(' ').append(amount)
                    .append(' ').append(resolved.data());
            return finishGive(cmd, ContentResult.BASE_ONLY, resolved, carrier);
        }
        cmd.append(' ').append(amount);
        return finishGive(cmd, result, resolved, carrier);
    }

    private ContentCommand finishGive(StringBuilder cmd, ContentResult result,
            LegacyIds.ResolvedMaterial resolved, boolean carrier) {
        if (resolved.substituted() && !carrier) {
            result = ContentResult.FALLBACK_BASE;
        }
        return new ContentCommand(List.of(cmd.toString()), result);
    }

    private boolean hasMeta(CustomItem item, LegacyIds.ResolvedMaterial resolved) {
        return item.displayName() != null || !item.lore().isEmpty()
                || (item.dyeColor() != null && LegacyIds.isLeatherArmor(resolved.id()))
                || (item.glint() && atLeast("1.8"));
    }

    /** display:{Name,Lore,color}。jsonEra は1.13以降のJSONテキスト形式。 */
    private String displayNbt(CustomItem item, LegacyIds.ResolvedMaterial resolved,
            boolean jsonEra) {
        List<String> parts = new ArrayList<>();
        if (item.displayName() != null) {
            parts.add(jsonEra
                    ? "Name:'" + jsonText(item.displayName()) + "'"
                    : "Name:\"" + escapePlain(item.displayName()) + "\"");
        }
        if (!item.lore().isEmpty()) {
            StringBuilder lore = new StringBuilder("Lore:[");
            for (int i = 0; i < item.lore().size(); i++) {
                if (i > 0) {
                    lore.append(',');
                }
                lore.append(jsonEra
                        ? "'" + jsonText(item.lore().get(i)) + "'"
                        : "\"" + escapePlain(item.lore().get(i)) + "\"");
            }
            parts.add(lore.append(']').toString());
        }
        if (item.dyeColor() != null && LegacyIds.isLeatherArmor(resolved.id())) {
            parts.add("color:" + item.dyeColor());
        }
        return parts.isEmpty() ? null
                : "display:{" + String.join(",", parts) + "}";
    }

    /** 光沢用NBT。1.8未満は隠せないため付けない（null）。 */
    private String glintNbt(CustomItem item) {
        if (!item.glint() || !atLeast("1.8")) {
            return null;
        }
        if (atLeast("1.13")) {
            return "Enchantments:[{id:\"minecraft:unbreaking\",lvl:1s}],HideFlags:1";
        }
        return "ench:[{id:34,lvl:1}],HideFlags:1";
    }

    private void appendGlintNbt(StringBuilder cmd, CustomItem item) {
        String glint = glintNbt(item);
        if (glint != null) {
            cmd.append(',').append(glint);
        }
    }

    private void appendNameLoreComponents(StringBuilder cmd, CustomItem item) {
        if (item.displayName() != null) {
            cmd.append(",minecraft:custom_name='")
                    .append(jsonText(item.displayName())).append('\'');
        }
        if (!item.lore().isEmpty()) {
            cmd.append(",minecraft:lore=[");
            for (int i = 0; i < item.lore().size(); i++) {
                if (i > 0) {
                    cmd.append(',');
                }
                cmd.append('\'').append(jsonText(item.lore().get(i))).append('\'');
            }
            cmd.append(']');
        }
    }

    private void appendGlintDyeComponents(StringBuilder cmd, CustomItem item,
            LegacyIds.ResolvedMaterial resolved) {
        if (item.glint()) {
            cmd.append(",minecraft:enchantment_glint_override=true");
        }
        if (item.dyeColor() != null && LegacyIds.isLeatherArmor(resolved.id())) {
            cmd.append(",minecraft:dyed_color=").append(item.dyeColor());
        }
    }

    /**
     * カスタムブロックの設置。全バージョンで成立するが、setblock が
     * 無い1.7.2未満と、ディメンション指定できない版のネザー/エンド
     * 指定だけは UNSUPPORTED（何も送らない）。
     * 1.19.4以降: item_display重ね。1.14〜1.19.3: 防具立て頭重ね。
     * 1.8〜1.13.2: 名前プレート。1.7.2〜1.7.10: ベースのみ。
     */
    public ContentCommand placeCustomBlock(Location loc, CustomBlock block) {
        String prefix = contentDimensionPrefix(loc.world());
        if (prefix == null || !atLeast("1.7.2")) {
            return new ContentCommand(List.of(), ContentResult.UNSUPPORTED);
        }
        LegacyIds.ResolvedMaterial resolved = LegacyIds.resolveMaterial(
                block.baseBlockId(), minecraftVersion, block.fallbackBaseBlockId());
        BlockPos pos = loc.blockPos();
        String setblock;
        if (atLeast("1.13")) {
            String state = !resolved.substituted() && block.baseBlockState() != null
                    ? block.baseBlockState() : "";
            setblock = prefix + "setblock " + pos.x() + " " + pos.y() + " "
                    + pos.z() + " minecraft:" + resolved.id() + state;
        } else {
            String legacyName = resolved.entry() != null
                    ? resolved.entry().legacyName() : resolved.id();
            setblock = prefix + "setblock " + pos.x() + " " + pos.y() + " "
                    + pos.z() + " minecraft:" + legacyName + " " + resolved.data();
        }
        List<String> commands = new ArrayList<>();
        commands.add(setblock);
        ContentResult result;
        String tag = "detergent_content_block_"
                + block.id().namespace().replace('-', '_')
                + "_" + block.id().key().replace('-', '_').replace('/', '_');
        if (atLeast("1.19.4")) {
            String itemNbt;
            if (atLeast("1.21.4")) {
                itemNbt = "{id:\"minecraft:" + resolved.id()
                        + "\",count:1,components:{"
                        + "\"minecraft:item_model\":\"" + block.itemModelId() + "\"}}";
            } else if (atLeast("1.20.5")) {
                itemNbt = "{id:\"minecraft:" + resolved.id()
                        + "\",count:1,components:{"
                        + "\"minecraft:custom_model_data\":"
                        + block.customModelData() + "}}";
            } else {
                itemNbt = "{id:\"minecraft:" + resolved.id()
                        + "\",Count:1b,tag:{CustomModelData:"
                        + block.customModelData() + "}}";
            }
            commands.add(prefix + "summon minecraft:item_display "
                    + num(pos.x() + 0.5) + " " + num(pos.y() + 0.5) + " "
                    + num(pos.z() + 0.5)
                    + " {item:" + itemNbt + ",Tags:[\"" + tag + "\"]"
                    + ",transformation:{left_rotation:[0f,0f,0f,1f]"
                    + ",right_rotation:[0f,0f,0f,1f]"
                    + ",translation:[0f,0f,0f],scale:[1.001f,1.001f,1.001f]}}");
            result = ContentResult.BLOCK_WITH_OVERLAY;
        } else if (atLeast("1.14")) {
            // 防具立ての頭にカスタムモデルアイテムを被せる（大きさ・位置は近似）
            String head = "{id:\"minecraft:" + resolved.id()
                    + "\",Count:1b,tag:{CustomModelData:"
                    + block.customModelData() + "}}";
            commands.add(prefix + "summon minecraft:armor_stand "
                    + num(pos.x() + 0.5) + " " + num(pos.y() - 0.2) + " "
                    + num(pos.z() + 0.5)
                    + " {Invisible:1b,Marker:1b,NoGravity:1b,Small:1b"
                    + ",ArmorItems:[{},{},{}," + head + "]"
                    + ",Tags:[\"" + tag + "\"]}");
            result = ContentResult.BLOCK_WITH_OVERLAY;
        } else if (atLeast("1.8")) {
            String name = block.displayName() != null
                    ? block.displayName() : block.id().key();
            String customName = atLeast("1.13")
                    ? "CustomName:'" + jsonText(name) + "'"
                    : "CustomName:\"" + escapePlain(name) + "\"";
            boolean noGravity = atLeast("1.10");
            String standName = atLeast("1.11")
                    ? "minecraft:armor_stand" : "ArmorStand";
            commands.add(prefix + "summon " + standName + " "
                    + num(pos.x() + 0.5) + " "
                    + num(noGravity ? pos.y() : pos.y() + 1) + " "
                    + num(pos.z() + 0.5)
                    + " {Invisible:1b,Marker:1b,Small:1b"
                    + (noGravity ? ",NoGravity:1b" : "")
                    + "," + customName + ",CustomNameVisible:1b"
                    + (atLeast("1.9") ? ",Tags:[\"" + tag + "\"]" : "")
                    + "}");
            result = ContentResult.BLOCK_NAMEPLATE;
        } else {
            result = ContentResult.BASE_BLOCK_ONLY;
        }
        if (resolved.substituted()) {
            result = ContentResult.FALLBACK_BASE;
        }
        return new ContentCommand(List.copyOf(commands), result);
    }

    /**
     * カスタムmobの召喚。全バージョンで成立するが、セレクタも
     * summon も無い1.4.2未満と、ディメンション指定できない版の
     * ネザー/エンド指定だけは UNSUPPORTED。
     * 1.7.2以降: summon（旧名/NBT/属性/装備/エフェクトは版別変換）。
     * 1.4.2〜1.6.4: 最寄りプレイヤーへスポーンエッグ配布。
     * 装備のカスタムアイテム解決は呼び出し側が済ませ、
     * equipmentItems に素材ID→CustomItem（無ければnull）の対応を渡す。
     */
    public ContentCommand summonCustomMob(Location loc, CustomMob mob,
            Map<String, CustomItem> equipmentItems) {
        String prefix = contentDimensionPrefix(loc.world());
        if (prefix == null || !atLeast("1.4.2")) {
            return new ContentCommand(List.of(), ContentResult.UNSUPPORTED);
        }
        LegacyIds.ResolvedEntity resolved = LegacyIds.resolveEntity(
                mob.baseEntityId(), minecraftVersion, mob.fallbackBaseEntityId());
        if (!atLeast("1.7.2")) {
            int eggData = resolved.entry() != null
                    ? resolved.entry().spawnEggData() : -1;
            boolean eggFallback = eggData < 0;
            if (eggFallback) {
                eggData = 54; // ゾンビのスポーンエッグ
            }
            ContentResult result = resolved.substituted() || eggFallback
                    ? ContentResult.MOB_FALLBACK : ContentResult.SPAWN_EGG_ONLY;
            return new ContentCommand(
                    List.of("give @p 383 1 " + eggData), result);
        }
        boolean partial = false;
        List<String> nbt = new ArrayList<>();
        if (mob.displayName() != null) {
            nbt.add(atLeast("1.13")
                    ? "CustomName:'" + jsonText(mob.displayName()) + "'"
                    : "CustomName:\"" + escapePlain(mob.displayName()) + "\"");
            nbt.add("CustomNameVisible:1b");
        }
        if (mob.maxHealth() != null) {
            nbt.add("Health:" + num(mob.maxHealth()) + "f");
        }
        if (mob.glowing()) {
            if (atLeast("1.9")) {
                nbt.add("Glowing:1b");
            } else {
                partial = true;
            }
        }
        if (mob.size() != null) {
            nbt.add("Size:" + mob.size());
        }
        List<String> attrs = new ArrayList<>();
        if (mob.maxHealth() != null) {
            attrs.add(attributeEntry("max_health", mob.maxHealth()));
        }
        if (mob.movementSpeed() != null) {
            attrs.add(attributeEntry("movement_speed", mob.movementSpeed()));
        }
        if (!attrs.isEmpty()) {
            nbt.add("Attributes:[" + String.join(",", attrs) + "]");
        }
        boolean[] equipmentPartial = {false};
        CustomMob.Equipment eq = mob.equipment();
        if (!eq.isEmpty()) {
            if (atLeast("1.9")) {
                nbt.add("HandItems:["
                        + itemNbt(eq.mainHand(), equipmentItems, equipmentPartial)
                        + "," + itemNbt(eq.offHand(), equipmentItems, equipmentPartial)
                        + "]");
                nbt.add("ArmorItems:["
                        + itemNbt(eq.boots(), equipmentItems, equipmentPartial)
                        + "," + itemNbt(eq.leggings(), equipmentItems, equipmentPartial)
                        + "," + itemNbt(eq.chestplate(), equipmentItems, equipmentPartial)
                        + "," + itemNbt(eq.helmet(), equipmentItems, equipmentPartial)
                        + "]");
                nbt.add("HandDropChances:[0f,0f],ArmorDropChances:[0f,0f,0f,0f]");
            } else {
                if (eq.offHand() != null) {
                    partial = true;
                }
                nbt.add("Equipment:["
                        + itemNbt(eq.mainHand(), equipmentItems, equipmentPartial)
                        + "," + itemNbt(eq.boots(), equipmentItems, equipmentPartial)
                        + "," + itemNbt(eq.leggings(), equipmentItems, equipmentPartial)
                        + "," + itemNbt(eq.chestplate(), equipmentItems, equipmentPartial)
                        + "," + itemNbt(eq.helmet(), equipmentItems, equipmentPartial)
                        + "]");
                nbt.add("DropChances:[0f,0f,0f,0f,0f]");
            }
        }
        partial |= equipmentPartial[0];
        if (!atLeast("1.13") && !mob.effects().isEmpty()) {
            List<String> active = new ArrayList<>();
            for (CustomMob.Effect effect : mob.effects()) {
                Integer numericId = LegacyIds.effectNumericId(
                        effect.effectId(), minecraftVersion);
                if (numericId == null) {
                    partial = true;
                    continue;
                }
                long ticks = Math.min((long) effect.durationSeconds() * 20L,
                        999_999L);
                active.add("{Id:" + numericId + "b,Amplifier:"
                        + effect.amplifier() + "b,Duration:" + ticks
                        + ",ShowParticles:0b}");
            }
            if (!active.isEmpty()) {
                nbt.add("ActiveEffects:[" + String.join(",", active) + "]");
            }
        }
        if (atLeast("1.9")) {
            nbt.add("Tags:[\"" + mob.tag() + "\"]");
        }
        String entityName = atLeast("1.11")
                ? "minecraft:" + resolved.id()
                : (resolved.entry() != null
                        ? resolved.entry().legacyName() : resolved.id());
        List<String> commands = new ArrayList<>();
        commands.add(prefix + "summon " + entityName + " "
                + num(loc.x()) + " " + num(loc.y()) + " " + num(loc.z())
                + " {" + String.join(",", nbt) + "}");
        if (atLeast("1.13")) {
            for (CustomMob.Effect effect : mob.effects()) {
                commands.add(prefix
                        + "effect give @e[tag=" + mob.tag()
                        + ",limit=1,sort=nearest] "
                        + effect.effectId() + " " + effect.durationSeconds()
                        + " " + effect.amplifier() + " true");
            }
        }
        ContentResult result = resolved.substituted()
                ? ContentResult.MOB_FALLBACK
                : (partial ? ContentResult.PARTIAL : ContentResult.FULL);
        return new ContentCommand(List.copyOf(commands), result);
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

    /**
     * 装備アイテムのNBT。カスタムアイテムはその版の見た目手段で、
     * 通常素材は存在確認つきで変換する。差し替えが起きたら
     * partialFlag を立てる。
     */
    private String itemNbt(String ref, Map<String, CustomItem> equipmentItems,
            boolean[] partialFlag) {
        if (ref == null) {
            return "{}";
        }
        CustomItem custom = equipmentItems == null ? null : equipmentItems.get(ref);
        String materialRef = custom != null ? custom.baseMaterialId() : ref;
        String fallbackRef = custom != null ? custom.fallbackBaseMaterialId() : null;
        LegacyIds.ResolvedMaterial resolved = LegacyIds.resolveMaterial(
                materialRef, minecraftVersion, fallbackRef);
        if (resolved.substituted()) {
            partialFlag[0] = true;
        }
        String id = atLeast("1.13") || resolved.entry() == null
                ? "minecraft:" + resolved.id()
                : "minecraft:" + resolved.entry().legacyName();
        if (atLeast("1.20.5")) {
            StringBuilder sb = new StringBuilder("{id:\"").append(id)
                    .append("\",count:1");
            if (custom != null) {
                sb.append(",components:{");
                if (atLeast("1.21.4")) {
                    sb.append("\"minecraft:item_model\":\"")
                            .append(custom.modelId()).append("\"");
                } else {
                    sb.append("\"minecraft:custom_model_data\":")
                            .append(custom.customModelData());
                }
                if (custom.glint()) {
                    sb.append(",\"minecraft:enchantment_glint_override\":true");
                }
                sb.append('}');
            }
            return sb.append('}').toString();
        }
        StringBuilder sb = new StringBuilder("{id:\"").append(id)
                .append("\",Count:1b");
        List<String> tag = new ArrayList<>();
        if (custom != null) {
            if (atLeast("1.14")) {
                tag.add("CustomModelData:" + custom.customModelData());
                String display = displayNbt(custom, resolved, true);
                if (display != null) {
                    tag.add(display);
                }
            } else if (atLeast("1.9") && resolved.damageable()) {
                sb.append(",Damage:").append(LegacyIds.damageValueFor(
                        custom.customModelData(), resolved.entry().durability()))
                        .append('s');
                tag.add("Unbreakable:1");
                String display = displayNbt(custom, resolved, atLeast("1.13"));
                if (display != null) {
                    tag.add(display);
                }
            } else {
                String display = displayNbt(custom, resolved, atLeast("1.13"));
                if (display != null) {
                    tag.add(display);
                }
            }
            String glint = glintNbt(custom);
            if (glint != null) {
                tag.add(glint);
            }
        } else if (!atLeast("1.13") && resolved.data() != 0) {
            sb.append(",Damage:").append(resolved.data()).append('s');
        }
        if (!tag.isEmpty()) {
            sb.append(",tag:{").append(String.join(",", tag)).append('}');
        }
        return sb.append('}').toString();
    }
}

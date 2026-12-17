package io.detergentmc.core.bridge;

import io.detergentmc.api.BlockPos;
import io.detergentmc.api.BlockType;
import io.detergentmc.api.EntityType;
import io.detergentmc.api.GameMode;
import io.detergentmc.api.ItemStack;
import io.detergentmc.api.Location;
import io.detergentmc.api.Weather;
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
}

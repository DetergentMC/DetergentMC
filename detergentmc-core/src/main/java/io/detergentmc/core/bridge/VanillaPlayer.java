package io.detergentmc.core.bridge;

import io.detergentmc.api.GameMode;
import io.detergentmc.api.ItemStack;
import io.detergentmc.api.Location;
import io.detergentmc.api.Player;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * A connected player, backed by the vanilla server.
 *
 * <p>Messages are delivered through the vanilla console as
 * {@code /tellraw <name> {"text":"..."}}. The JSON is built here with
 * correct escaping, and the text is sent as UTF-8 so Japanese is not
 * garbled. The player name is never broadcast: {@code tellraw} targets
 * only this player.
 */
public final class VanillaPlayer implements Player {

    private final String name;
    private final UUID uuid;
    private final VanillaCommandSink sink;
    private volatile Locale locale;
    private volatile boolean online = true;
    private volatile VanillaCommands commands = new VanillaCommands("1.20.4");
    private volatile VanillaQuery query;

    public VanillaPlayer(String name, UUID uuid, Locale locale, VanillaCommandSink sink) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("player name is required");
        }
        if (uuid == null) {
            throw new IllegalArgumentException("player uuid is required");
        }
        if (locale == null) {
            throw new IllegalArgumentException("player locale is required");
        }
        if (sink == null) {
            throw new IllegalArgumentException("command sink is required");
        }
        this.name = name;
        this.uuid = uuid;
        this.locale = locale;
        this.sink = sink;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public UUID uuid() {
        return uuid;
    }

    @Override
    public Locale locale() {
        return locale;
    }

    /** Changes this player's preferred locale (for example via {@code /lang}). */
    public void setLocale(Locale locale) {
        if (locale == null) {
            throw new IllegalArgumentException("locale is required");
        }
        this.locale = locale;
    }

    @Override
    public boolean isOnline() {
        return online;
    }

    /** 接続状態を更新する（PlayerRegistry が参加/退出で呼ぶ）。 */
    public void setOnline(boolean online) {
        this.online = online;
    }

    @Override
    public void kick(String reason) {
        String text = reason == null ? "" : reason.replaceAll("[\\r\\n]+", " ").trim();
        sink.sendCommand(text.isEmpty() ? "kick " + name : "kick " + name + " " + text);
    }

    /** 内部サーバーのバージョンを設定する（コマンド構文の版差吸収用）。 */
    public void setMinecraftVersion(String minecraftVersion) {
        this.commands = new VanillaCommands(minecraftVersion);
    }

    /** 取得系APIの照会経路（RCON）を結び付ける。nullで解除。 */
    public void setQuery(VanillaQuery query) {
        this.query = query;
    }

    private <T> CompletableFuture<T> noQuery(String feature) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException(
                feature + " is unavailable: RCON query is not connected"));
    }

    @Override
    public CompletableFuture<Location> locationAsync() {
        VanillaQuery q = query;
        return q == null ? noQuery("locationAsync") : q.playerLocation(name);
    }

    @Override
    public CompletableFuture<Double> healthAsync() {
        VanillaQuery q = query;
        return q == null ? noQuery("healthAsync") : q.playerHealth(name);
    }

    @Override
    public CompletableFuture<Integer> foodLevelAsync() {
        VanillaQuery q = query;
        return q == null ? noQuery("foodLevelAsync") : q.playerFoodLevel(name);
    }

    @Override
    public CompletableFuture<GameMode> gameModeAsync() {
        VanillaQuery q = query;
        return q == null ? noQuery("gameModeAsync") : q.playerGameMode(name);
    }

    @Override
    public void teleport(Location location) {
        sink.sendCommand(commands.teleport(name, location));
    }

    @Override
    public void giveItem(ItemStack item) {
        sink.sendCommand(commands.give(name, item));
    }

    @Override
    public void sendTitle(String title, String subtitle) {
        for (String line : commands.title(name, title, subtitle).split("\n")) {
            sink.sendCommand(line);
        }
    }

    @Override
    public void sendActionBar(String message) {
        sink.sendCommand(commands.actionBar(name, message));
    }

    @Override
    public void playSound(String soundId, float volume, float pitch) {
        sink.sendCommand(commands.playSound(name, soundId, volume, pitch));
    }

    @Override
    public void setGameMode(GameMode mode) {
        sink.sendCommand(commands.gameMode(name, mode));
    }

    @Override
    public void setHealth(double health) {
        sink.sendCommand(commands.setHealth(name, health));
    }

    @Override
    public void setFoodLevel(int foodLevel) {
        sink.sendCommand(commands.setFoodLevel(name, foodLevel));
    }

    @Override
    public void sendMessage(String message) {
        if (message == null) {
            return;
        }
        sink.sendCommand(tellrawCommand(name, message));
    }

    /**
     * Builds the vanilla console line that sends {@code message} to
     * {@code playerName} only: {@code tellraw <name> {"text":"..."}}.
     */
    public static String tellrawCommand(String playerName, String message) {
        return "tellraw " + playerName + " {\"text\":\"" + escapeJson(message) + "\"}";
    }

    /**
     * Escapes a string for use inside a JSON string literal. Non-ASCII
     * characters (Japanese included) are left as-is so they travel as
     * UTF-8; only {@code "}, {@code \} and control characters are escaped.
     */
    public static String escapeJson(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    /**
     * Resolves a player's UUID from the vanilla log. When the log line
     * carried a real (Mojang) UUID it is used as-is; when it is missing or
     * unparsable (for example in offline mode) a deterministic UUID is
     * derived from the name, the same way vanilla does for offline players:
     * {@code UUID.nameUUIDFromBytes("OfflinePlayer:" + name)}.
     */
    public static UUID resolveUuid(String name, String uuidText) {
        if (uuidText != null && !uuidText.isBlank()) {
            try {
                return UUID.fromString(uuidText.trim());
            } catch (IllegalArgumentException ignored) {
                // fall through to the deterministic offline UUID
            }
        }
        return UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }
}

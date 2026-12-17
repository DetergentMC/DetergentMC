package io.detergentmc.core.bridge;

import io.detergentmc.api.CommandSender;
import io.detergentmc.api.Player;
import io.detergentmc.api.Translator;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BiPredicate;

/** A player as a {@link CommandSender}: replies go back to that player via tellraw. */
public final class PlayerCommandSender implements CommandSender {

    private final VanillaPlayer player;
    private final Translator translator;
    private final BiPredicate<String, String> permissionChecker;

    public PlayerCommandSender(VanillaPlayer player, Translator translator) {
        this(player, translator, (name, permission) -> false);
    }

    /**
     * @param permissionChecker (プレイヤー名, 権限名) -&gt; 権限を持つか。
     *        detergentmc.yml の permissions 設定から作られる。
     */
    public PlayerCommandSender(VanillaPlayer player, Translator translator,
            BiPredicate<String, String> permissionChecker) {
        if (player == null) {
            throw new IllegalArgumentException("player is required");
        }
        if (translator == null) {
            throw new IllegalArgumentException("translator is required");
        }
        this.player = player;
        this.translator = translator;
        this.permissionChecker = permissionChecker == null
                ? (name, permission) -> false : permissionChecker;
    }

    /** The player behind this sender. */
    public VanillaPlayer vanillaPlayer() {
        return player;
    }

    @Override
    public boolean isPlayer() {
        return true;
    }

    @Override
    public Optional<Player> player() {
        return Optional.of(player);
    }

    @Override
    public boolean hasPermission(String permission) {
        return permission != null && permissionChecker.test(player.name(), permission);
    }

    @Override
    public String name() {
        return player.name();
    }

    @Override
    public Locale locale() {
        return player.locale();
    }

    @Override
    public void sendMessage(String message) {
        player.sendMessage(message);
    }

    @Override
    public void sendMessage(String key, Object... args) {
        player.sendMessage(translator.translate(key, player.locale(), args));
    }
}

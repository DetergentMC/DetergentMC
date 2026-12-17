package io.detergentmc.api;

import java.util.Locale;
import java.util.Optional;

/** Someone who can run a command: a player or the server console. */
public interface CommandSender {

    /** Display name of the sender. */
    String name();

    /** The sender's preferred locale (for translated replies). */
    Locale locale();

    /** Sends a message to this sender. */
    void sendMessage(String message);

    /** Sends a translated message (key from the locale files). */
    default void sendMessage(String key, Object... args) {
        sendMessage(key);
    }

    /** 送信者がプレイヤーか（コンソールなら false）。 */
    default boolean isPlayer() {
        return false;
    }

    /** 送信者のプレイヤー。コンソールなら空。 */
    default Optional<Player> player() {
        return Optional.empty();
    }

    /**
     * 権限を持つか。コンソールは全権限を持つ。プレイヤーは
     * detergentmc.yml の permissions.ops（全権限）または
     * permissions.default（全員に与える権限一覧）で決まる。
     */
    default boolean hasPermission(String permission) {
        return !isPlayer();
    }
}

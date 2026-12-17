package io.detergentmc.core;

import io.detergentmc.api.Player;
import io.detergentmc.api.Server;
import io.detergentmc.api.VersionAdapter;
import io.detergentmc.core.bridge.PlayerRegistry;
import java.util.List;
import java.util.Optional;

/** The core's implementation of the version-independent {@link Server} view. */
public final class CoreServer implements Server {

    public static final String DETERGENT_VERSION = "0.1.0";

    private final VersionAdapter adapter;
    private volatile PlayerRegistry playerRegistry;

    public CoreServer(VersionAdapter adapter) {
        this.adapter = adapter;
    }

    @Override
    public String detergentVersion() {
        return DETERGENT_VERSION;
    }

    @Override
    public String minecraftVersion() {
        return adapter.minecraftVersion();
    }

    @Override
    public int protocolVersion() {
        return adapter.protocolVersion();
    }

    @Override
    public VersionAdapter adapter() {
        return adapter;
    }

    /** 内部サーバー起動時に接続管理を結び付ける（それまでは空一覧）。 */
    public void setPlayerRegistry(PlayerRegistry playerRegistry) {
        this.playerRegistry = playerRegistry;
    }

    @Override
    public List<Player> onlinePlayers() {
        PlayerRegistry registry = playerRegistry;
        return registry == null ? List.of() : List.copyOf(registry.onlinePlayers());
    }

    @Override
    public Optional<Player> getPlayer(String name) {
        PlayerRegistry registry = playerRegistry;
        if (registry == null || name == null) {
            return Optional.empty();
        }
        return registry.onlinePlayers().stream()
                .filter(player -> player.name().equalsIgnoreCase(name))
                .map(player -> (Player) player)
                .findFirst();
    }

    @Override
    public void broadcastMessage(String message) {
        if (message == null) {
            return;
        }
        onlinePlayers().forEach(player -> player.sendMessage(message));
    }
}

package io.detergentmc.core;

import io.detergentmc.api.Player;
import io.detergentmc.api.Server;
import io.detergentmc.api.VersionAdapter;
import io.detergentmc.api.Location;
import io.detergentmc.api.World;
import io.detergentmc.core.bridge.PlayerRegistry;
import io.detergentmc.core.bridge.VanillaCommandSink;
import io.detergentmc.core.bridge.VanillaCommands;
import io.detergentmc.core.bridge.VanillaQuery;
import io.detergentmc.core.bridge.VanillaWorld;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** The core's implementation of the version-independent {@link Server} view. */
public final class CoreServer implements Server {

    public static final String DETERGENT_VERSION = "0.1.0";

    private final VersionAdapter adapter;
    private volatile PlayerRegistry playerRegistry;
    private volatile VanillaCommandSink commandSink;
    private volatile VanillaQuery query;
    private volatile String motd = "";
    private volatile int maxPlayers = -1;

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

    /** 内部サーバー起動時にバニラコンソールへの送信経路を結び付ける。 */
    public void setCommandSink(VanillaCommandSink commandSink) {
        this.commandSink = commandSink;
    }

    /** 内部サーバー起動時に取得系APIの照会経路（RCON）を結び付ける。 */
    public void setQuery(VanillaQuery query) {
        this.query = query;
    }

    @Override
    public CompletableFuture<String> queryCommandAsync(String vanillaCommand) {
        VanillaQuery q = query;
        if (q == null) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException(
                    "queryCommandAsync is unavailable before the vanilla server starts"
                            + " or when RCON is disabled"));
        }
        return q.queryCommand(vanillaCommand);
    }

    public void setMotd(String motd) {
        this.motd = motd == null ? "" : motd;
    }

    public void setMaxPlayers(int maxPlayers) {
        this.maxPlayers = maxPlayers;
    }

    @Override
    public List<World> worlds() {
        VanillaCommandSink sink = commandSink;
        if (sink == null) {
            return List.of();
        }
        VanillaCommands commands = new VanillaCommands(minecraftVersion());
        return List.of(
                new VanillaWorld(Location.OVERWORLD, sink, commands, query),
                new VanillaWorld(Location.NETHER, sink, commands, query),
                new VanillaWorld(Location.END, sink, commands, query));
    }

    @Override
    public void dispatchCommand(String vanillaCommand) {
        VanillaCommandSink sink = commandSink;
        if (sink == null) {
            throw new UnsupportedOperationException(
                    "dispatchCommand is unavailable before the vanilla server starts");
        }
        if (vanillaCommand == null || vanillaCommand.isBlank()) {
            return;
        }
        String line = vanillaCommand.trim();
        if (line.startsWith("/")) {
            line = line.substring(1);
        }
        sink.sendCommand(line);
    }

    @Override
    public String motd() {
        return motd;
    }

    @Override
    public int maxPlayers() {
        return maxPlayers;
    }

    @Override
    public void broadcastMessage(String message) {
        if (message == null) {
            return;
        }
        onlinePlayers().forEach(player -> player.sendMessage(message));
    }
}

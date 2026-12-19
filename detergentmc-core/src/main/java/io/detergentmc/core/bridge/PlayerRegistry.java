package io.detergentmc.core.bridge;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Tracks the players currently online: name -&gt; {@link VanillaPlayer}.
 * A player is created on join and removed on leave. The locale a player
 * starts with comes from the {@link PlayerLocaleStore} (their saved
 * {@code /lang} choice), falling back to the server default.
 */
public final class PlayerRegistry {

    private final PlayerLocaleStore localeStore;
    private final Locale defaultLocale;
    private final VanillaCommandSink sink;
    private final ConcurrentMap<String, VanillaPlayer> online = new ConcurrentHashMap<>();
    private volatile String minecraftVersion = "1.20.4";
    private volatile VanillaQuery query;

    public PlayerRegistry(PlayerLocaleStore localeStore, Locale defaultLocale,
            VanillaCommandSink sink) {
        if (localeStore == null) {
            throw new IllegalArgumentException("locale store is required");
        }
        if (sink == null) {
            throw new IllegalArgumentException("command sink is required");
        }
        this.localeStore = localeStore;
        this.defaultLocale = defaultLocale == null ? localeStore.defaultLocale() : defaultLocale;
        this.sink = sink;
    }

    /** 内部サーバーのバージョンを全プレイヤーへ伝える。 */
    public void setMinecraftVersion(String minecraftVersion) {
        this.minecraftVersion = minecraftVersion;
        online.values().forEach(player -> player.setMinecraftVersion(minecraftVersion));
    }

    /** 取得系APIの照会経路（RCON）を全プレイヤーへ結び付ける。 */
    public void setQuery(VanillaQuery query) {
        this.query = query;
        online.values().forEach(player -> player.setQuery(query));
    }

    public PlayerLocaleStore localeStore() {
        return localeStore;
    }

    public Locale defaultLocale() {
        return defaultLocale;
    }

    /**
     * Returns the online player with this name, creating (and registering)
     * one when this is the first time the name is seen. {@code uuidText} is
     * the Mojang UUID from the vanilla log, or blank when it was not seen;
     * in that case a deterministic offline UUID is derived from the name.
     */
    public VanillaPlayer getOrCreate(String name, String uuidText) {
        VanillaPlayer existing = online.get(name);
        if (existing != null) {
            return existing;
        }
        UUID uuid = VanillaPlayer.resolveUuid(name, uuidText);
        VanillaPlayer created = new VanillaPlayer(name, uuid, localeStore.localeFor(name), sink);
        created.setMinecraftVersion(minecraftVersion);
        created.setQuery(query);
        VanillaPlayer raced = online.putIfAbsent(name, created);
        VanillaPlayer result = raced != null ? raced : created;
        result.setOnline(true);
        return result;
    }

    /** The online player with this name, if any. */
    public Optional<VanillaPlayer> find(String name) {
        return Optional.ofNullable(online.get(name));
    }

    /** Removes the player with this name. Returns the removed player, if any. */
    public Optional<VanillaPlayer> remove(String name) {
        VanillaPlayer removed = online.remove(name);
        if (removed != null) {
            removed.setOnline(false);
        }
        return Optional.ofNullable(removed);
    }

    /** A snapshot of every player currently online. */
    public Collection<VanillaPlayer> onlinePlayers() {
        return List.copyOf(online.values());
    }

    /** Number of players currently online. */
    public int onlineCount() {
        return online.size();
    }
}

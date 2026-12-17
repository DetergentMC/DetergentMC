package io.detergentmc.core.content;

import io.detergentmc.api.Location;
import io.detergentmc.api.NamespacedKey;
import io.detergentmc.api.Player;
import io.detergentmc.api.Server;
import io.detergentmc.api.content.ContentRegistry;
import io.detergentmc.api.content.ContentResult;
import io.detergentmc.api.content.ContentSupport;
import io.detergentmc.api.content.CustomBlock;
import io.detergentmc.api.content.CustomItem;
import io.detergentmc.api.content.CustomMob;
import io.detergentmc.core.bridge.VanillaCommands;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * ContentRegistry の実装。登録は全バブル共有のストアに持ち、
 * バブル無効化時にそのバブルの登録だけ解除する
 * （SimpleServiceRegistry と同じ所有モデル）。
 * 操作は Server.dispatchCommand 経由でバニラコマンドを送る。
 * 全バージョンで成立し、再現度は ContentResult で返る。
 */
public final class ContentRegistryImpl {

    private static final Logger LOG = Logger.getLogger(ContentRegistryImpl.class.getName());

    private record Owned<T>(String ownerBubbleId, T value, Path jar) {
    }

    private final Server server;
    private final Path packOutput;
    private final Map<NamespacedKey, Owned<CustomItem>> items = new ConcurrentHashMap<>();
    private final Map<NamespacedKey, Owned<CustomBlock>> blocks = new ConcurrentHashMap<>();
    private final Map<NamespacedKey, Owned<CustomMob>> mobs = new ConcurrentHashMap<>();

    public ContentRegistryImpl(Server server, Path packOutput) {
        this.server = server;
        this.packOutput = packOutput;
    }

    /** バブル専用ビューを作る（登録の所有者はこのバブルになる）。 */
    public ContentRegistry forBubble(String bubbleId, Path jar) {
        return new ContentRegistry() {
            @Override
            public void registerItem(CustomItem item) {
                put(items, item.id(), new Owned<>(bubbleId, item, jar), "item");
                rebuildQuietly();
            }

            @Override
            public void registerBlock(CustomBlock block) {
                put(blocks, block.id(), new Owned<>(bubbleId, block, jar), "block");
                rebuildQuietly();
            }

            @Override
            public void registerMob(CustomMob mob) {
                put(mobs, mob.id(), new Owned<>(bubbleId, mob, jar), "mob");
                rebuildQuietly();
            }

            @Override
            public Optional<CustomItem> item(NamespacedKey id) {
                Owned<CustomItem> owned = items.get(id);
                return owned == null ? Optional.empty() : Optional.of(owned.value());
            }

            @Override
            public Optional<CustomBlock> block(NamespacedKey id) {
                Owned<CustomBlock> owned = blocks.get(id);
                return owned == null ? Optional.empty() : Optional.of(owned.value());
            }

            @Override
            public Optional<CustomMob> mob(NamespacedKey id) {
                Owned<CustomMob> owned = mobs.get(id);
                return owned == null ? Optional.empty() : Optional.of(owned.value());
            }

            @Override
            public List<CustomItem> items() {
                return items.values().stream().map(Owned::value).toList();
            }

            @Override
            public List<CustomBlock> blocks() {
                return blocks.values().stream().map(Owned::value).toList();
            }

            @Override
            public List<CustomMob> mobs() {
                return mobs.values().stream().map(Owned::value).toList();
            }

            @Override
            public ContentSupport support() {
                return ContentSupport.forVersion(server.minecraftVersion());
            }

            @Override
            public ContentResult give(Player player, NamespacedKey itemId, int amount) {
                CustomItem item = item(itemId).orElseThrow(() ->
                        new IllegalArgumentException("unknown custom item: " + itemId));
                VanillaCommands.ContentCommand command = commands()
                        .giveCustomItem(player.name(), item, amount);
                command.commands().forEach(server::dispatchCommand);
                return command.result();
            }

            @Override
            public ContentResult placeBlock(Location location, NamespacedKey blockId) {
                CustomBlock block = block(blockId).orElseThrow(() ->
                        new IllegalArgumentException("unknown custom block: " + blockId));
                VanillaCommands.ContentCommand command = commands()
                        .placeCustomBlock(location, block);
                command.commands().forEach(server::dispatchCommand);
                return command.result();
            }

            @Override
            public ContentResult spawnMob(Location location, NamespacedKey mobId) {
                CustomMob mob = mob(mobId).orElseThrow(() ->
                        new IllegalArgumentException("unknown custom mob: " + mobId));
                Map<String, CustomItem> equipmentItems = new LinkedHashMap<>();
                CustomMob.Equipment eq = mob.equipment();
                for (String ref : new String[] {eq.mainHand(), eq.offHand(), eq.helmet(),
                        eq.chestplate(), eq.leggings(), eq.boots()}) {
                    if (ref != null && ref.contains(":")) {
                        item(NamespacedKey.parse(ref))
                                .ifPresent(item -> equipmentItems.put(ref, item));
                    }
                }
                VanillaCommands.ContentCommand command = commands()
                        .summonCustomMob(location, mob, equipmentItems);
                command.commands().forEach(server::dispatchCommand);
                return command.result();
            }

            @Override
            public Path resourcePackPath() {
                return packOutput;
            }

            @Override
            public Path bedrockPackPath() {
                return packOutput.resolveSibling("detergentmc-content.mcpack");
            }

            @Override
            public Path rebuildResourcePack() {
                if (!resourcePackSupported()) {
                    throw new IllegalStateException(
                            "resource packs do not exist before Minecraft 1.6.1"
                                    + " (server is " + server.minecraftVersion() + ")");
                }
                try {
                    return rebuild();
                } catch (IOException e) {
                    throw new IllegalStateException("failed to build content resource pack", e);
                }
            }
        };
    }

    private VanillaCommands commands() {
        return new VanillaCommands(server.minecraftVersion());
    }

    private static <T> void put(Map<NamespacedKey, Owned<T>> map, NamespacedKey id,
            Owned<T> owned, String kind) {
        if (map.putIfAbsent(id, owned) != null) {
            throw new IllegalArgumentException(
                    "custom " + kind + " already registered: " + id);
        }
    }

    /** バブル無効化時に呼ぶ。そのバブルの登録を解除しパック再生成。 */
    public void unregisterAll(String bubbleId) {
        boolean removed = items.values().removeIf(o -> o.ownerBubbleId().equals(bubbleId));
        removed |= blocks.values().removeIf(o -> o.ownerBubbleId().equals(bubbleId));
        removed |= mobs.values().removeIf(o -> o.ownerBubbleId().equals(bubbleId));
        if (removed) {
            rebuildQuietly();
        }
    }

    private void rebuildQuietly() {
        try {
            rebuild();
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Failed to build content resource pack", e);
        }
    }

    private Path rebuild() throws IOException {
        // textureResource は所有バブルのjarから読む。リソースパス→jarの
        // 対応は登録時に決まるため、ここでは全登録を走査して解決する。
        Map<String, Path> resourceJars = new LinkedHashMap<>();
        items.values().forEach(o -> {
            if (o.value().textureResource() != null && o.jar() != null) {
                resourceJars.put(o.value().textureResource(), o.jar());
            }
        });
        blocks.values().forEach(o -> {
            if (o.value().textureResource() != null && o.jar() != null) {
                resourceJars.put(o.value().textureResource(), o.jar());
            }
        });
        java.util.function.Function<String, byte[]> resolver = resource -> {
                    Path jar = resourceJars.get(resource);
                    if (jar == null) {
                        return null;
                    }
                    try (ZipFile zip = new ZipFile(jar.toFile())) {
                        ZipEntry entry = zip.getEntry(resource);
                        if (entry == null) {
                            return null;
                        }
                        try (InputStream in = zip.getInputStream(entry)) {
                            return in.readAllBytes();
                        }
                    } catch (IOException e) {
                        LOG.log(Level.WARNING, "Failed to read texture " + resource, e);
                        return null;
                    }
                };
        List<CustomItem> itemList =
                items.values().stream().map(Owned::value).toList();
        List<CustomBlock> blockList =
                blocks.values().stream().map(Owned::value).toList();
        List<CustomMob> mobList =
                mobs.values().stream().map(Owned::value).toList();
        // 定義1つからJava用とBE用の両パックを自動生成する。
        // Java用パックが存在しない版（1.6.1未満、1.0.0含む）でもBE用は生成する。
        BedrockContentPackBuilder.build(
                packOutput.resolveSibling("detergentmc-content.mcpack"),
                itemList, blockList, mobList, resolver);
        if (ContentSupport.packFormatFor(server.minecraftVersion()) < 0) {
            return packOutput;
        }
        return ContentPackBuilder.build(packOutput, server.minecraftVersion(),
                itemList, blockList, mobList, resolver);
    }
}

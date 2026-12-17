package io.detergentmc.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.detergentmc.api.EntityType;
import io.detergentmc.api.Location;
import io.detergentmc.api.Material;
import io.detergentmc.api.NamespacedKey;
import io.detergentmc.api.Player;
import io.detergentmc.api.Server;
import io.detergentmc.api.VersionAdapter;
import io.detergentmc.api.content.ContentRegistry;
import io.detergentmc.api.content.ContentResult;
import io.detergentmc.api.content.CustomBlock;
import io.detergentmc.api.content.CustomItem;
import io.detergentmc.api.content.CustomMob;
import io.detergentmc.core.bridge.VanillaCommands;
import io.detergentmc.core.content.ContentRegistryImpl;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** カスタムコンテンツAPI（登録/版別コマンド/パック生成）の検証。 */
class ContentApiTest {

    @TempDir
    Path tempDir;

    private static CustomItem sword() {
        return CustomItem.builder(NamespacedKey.of("awa-content", "bubble_sword"))
                .displayName("泡の剣")
                .baseMaterial(Material.DIAMOND_SWORD)
                .customModelData(1001)
                .baseModelParent("minecraft:item/handheld")
                .build();
    }

    private static CustomBlock block() {
        return CustomBlock.builder(NamespacedKey.of("awa-content", "bubble_block"))
                .displayName("泡ブロック")
                .baseBlockId("minecraft:slime_block")
                .customModelData(2001)
                .build();
    }

    private static CustomMob slime() {
        return CustomMob.builder(NamespacedKey.of("awa-content", "bubble_slime"))
                .displayName("泡スライム")
                .baseEntity(EntityType.SLIME)
                .maxHealth(30)
                .size(2)
                .glowing(true)
                .effects(List.of(new CustomMob.Effect("minecraft:speed", 60, 0)))
                .build();
    }

    @Test
    void giveTranslationPerEra() {
        assertEquals(ContentResult.FULL,
                new VanillaCommands("1.21.4").giveCustomItem("Steve", sword(), 1).result());
        assertTrue(new VanillaCommands("1.21.4").giveCustomItem("Steve", sword(), 1)
                .commands().get(0).contains("minecraft:item_model='awa-content:item/bubble_sword'"));
        assertTrue(new VanillaCommands("1.20.5").giveCustomItem("Steve", sword(), 1)
                .commands().get(0).contains("minecraft:custom_model_data=1001"));
        assertTrue(new VanillaCommands("1.20.4").giveCustomItem("Steve", sword(), 1)
                .commands().get(0).contains("{CustomModelData:1001"));
        assertEquals(ContentResult.NAME_ONLY,
                new VanillaCommands("1.13.2").giveCustomItem("Steve", sword(), 1).result());
        VanillaCommands.ContentCommand legacy =
                new VanillaCommands("1.12.2").giveCustomItem("Steve", sword(), 2);
        assertEquals(ContentResult.BASE_ONLY, legacy.result());
        assertEquals("give Steve minecraft:diamond_sword 2", legacy.commands().get(0));
    }

    @Test
    void placeAndSummonPerEra() {
        VanillaCommands modern = new VanillaCommands("1.20.4");
        VanillaCommands.ContentCommand placed =
                modern.placeCustomBlock(Location.overworld(1, 64, 2), block());
        assertEquals(ContentResult.BLOCK_WITH_OVERLAY, placed.result());
        assertEquals("setblock 1 64 2 minecraft:slime_block", placed.commands().get(0));
        assertTrue(placed.commands().get(1).contains("summon minecraft:item_display 1.5 64.5 2.5"));
        assertTrue(placed.commands().get(1).contains("CustomModelData:2001"));

        VanillaCommands.ContentCommand old =
                new VanillaCommands("1.18.2").placeCustomBlock(Location.overworld(1, 64, 2), block());
        assertEquals(ContentResult.BASE_BLOCK_ONLY, old.result());
        assertEquals(1, old.commands().size());

        VanillaCommands.ContentCommand summoned =
                modern.summonCustomMob(Location.overworld(0, 64, 0), slime(), java.util.Map.of());
        assertTrue(summoned.commands().get(0).startsWith("summon minecraft:slime 0 64 0 {"));
        assertTrue(summoned.commands().get(0).contains("generic.max_health"));
        assertTrue(summoned.commands().get(0).contains("Size:2"));
        assertTrue(summoned.commands().get(1).contains("effect give @e[tag="));
        // エフェクトは1.13未満では例外（黙って落とさない）
        assertThrows(UnsupportedOperationException.class, () ->
                new VanillaCommands("1.12.2").summonCustomMob(
                        Location.overworld(0, 64, 0), slime(), java.util.Map.of()));
        // 1.21.2以降の属性ID
        assertTrue(new VanillaCommands("1.21.4")
                .summonCustomMob(Location.overworld(0, 64, 0), slime(), java.util.Map.of())
                .commands().get(0).contains("minecraft:max_health"));
    }

    @Test
    void registryDuplicatePackAndUnregister() throws Exception {
        List<String> sent = new ArrayList<>();
        Server server = new Server() {
            @Override public String detergentVersion() { return "0.1.0"; }
            @Override public String minecraftVersion() { return "1.20.4"; }
            @Override public int protocolVersion() { return 765; }
            @Override public VersionAdapter adapter() { return null; }
            @Override public void dispatchCommand(String command) { sent.add(command); }
        };
        Path pack = tempDir.resolve("resourcepacks/detergentmc-content.zip");
        ContentRegistryImpl impl = new ContentRegistryImpl(server, pack);
        ContentRegistry content = impl.forBubble("awa-content", null);
        content.registerItem(sword());
        content.registerBlock(block());
        content.registerMob(slime());
        assertThrows(IllegalArgumentException.class, () -> content.registerItem(sword()));

        Player steve = new Player() {
            @Override public String name() { return "Steve"; }
            @Override public UUID uuid() { return UUID.randomUUID(); }
            @Override public Locale locale() { return Locale.JAPANESE; }
            @Override public void sendMessage(String message) { }
        };
        assertEquals(ContentResult.FULL,
                content.give(steve, NamespacedKey.of("awa-content", "bubble_sword"), 1));
        assertEquals(ContentResult.BLOCK_WITH_OVERLAY, content.placeBlock(
                Location.overworld(1, 64, 2), NamespacedKey.of("awa-content", "bubble_block")));
        assertEquals(ContentResult.FULL, content.spawnMob(
                Location.overworld(0, 64, 0), NamespacedKey.of("awa-content", "bubble_slime")));
        assertEquals(5, sent.size());

        // パック構造: mcmeta / モデル / テクスチャ / override / items定義
        assertTrue(Files.exists(pack));
        assertTrue(Files.exists(pack.resolveSibling(pack.getFileName() + ".sha1")));
        try (ZipFile zip = new ZipFile(pack.toFile())) {
            String mcmeta = new String(zip.getInputStream(
                    zip.getEntry("pack.mcmeta")).readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(mcmeta.contains("\"pack_format\":22"), mcmeta);
            assertTrue(zip.getEntry("assets/awa-content/models/item/bubble_sword.json") != null);
            assertTrue(zip.getEntry("assets/awa-content/textures/item/bubble_sword.png") != null);
            assertTrue(zip.getEntry("assets/awa-content/items/bubble_sword.json") != null);
            assertTrue(zip.getEntry("assets/awa-content/models/block/bubble_block.json") != null);
            String override = new String(zip.getInputStream(zip.getEntry(
                    "assets/minecraft/models/item/diamond_sword.json")).readAllBytes(),
                    StandardCharsets.UTF_8);
            assertTrue(override.contains("custom_model_data"), override);
            assertTrue(override.contains("awa-content:item/bubble_sword"), override);
        }

        impl.unregisterAll("awa-content");
        assertTrue(content.items().isEmpty());
        assertTrue(content.blocks().isEmpty());
        assertTrue(content.mobs().isEmpty());
    }
}

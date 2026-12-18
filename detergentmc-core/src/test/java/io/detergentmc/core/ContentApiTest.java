package io.detergentmc.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import io.detergentmc.api.content.ContentSupport;
import io.detergentmc.api.content.CustomBlock;
import io.detergentmc.api.content.CustomItem;
import io.detergentmc.api.content.CustomMob;
import io.detergentmc.core.bridge.VanillaCommands;
import io.detergentmc.core.content.ContentPackBuilder;
import io.detergentmc.core.content.ContentRegistryImpl;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** カスタムコンテンツAPI（登録/全バージョン対応/パック生成）の検証。 */
class ContentApiTest {

    @TempDir
    Path tempDir;

    private static CustomItem sword() {
        return CustomItem.builder(NamespacedKey.of("awa-content", "bubble_sword"))
                .displayName("泡の剣")
                .baseMaterial(Material.DIAMOND_SWORD)
                .customModelData(1001)
                .baseModelParent("minecraft:item/handheld")
                .glint(true)
                .build();
    }

    private static CustomItem soap() {
        return CustomItem.builder(NamespacedKey.of("awa-content", "soap"))
                .displayName("石鹸")
                .baseMaterialId("minecraft:slime_ball")
                .fallbackBaseMaterialId("minecraft:wooden_shovel")
                .customModelData(1002)
                .build();
    }

    private static CustomBlock block() {
        return CustomBlock.builder(NamespacedKey.of("awa-content", "bubble_block"))
                .displayName("泡ブロック")
                .baseBlockId("minecraft:slime_block")
                .fallbackBaseBlockId("minecraft:light_blue_wool")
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
        // 1.9〜1.13.2: 耐久値モデルoverride（1561-1001=560）
        VanillaCommands.ContentCommand damageEra =
                new VanillaCommands("1.12.2").giveCustomItem("Steve", sword(), 1);
        assertEquals(ContentResult.DAMAGE_MODEL, damageEra.result());
        assertTrue(damageEra.commands().get(0).startsWith(
                "give Steve minecraft:diamond_sword 1 560 {Unbreakable:1,display:{Name:\"泡の剣\""),
                damageEra.commands().get(0));
        assertEquals(ContentResult.DAMAGE_MODEL,
                new VanillaCommands("1.13.2").giveCustomItem("Steve", sword(), 1).result());
        // 耐久の無い素材は代替の器で DAMAGE_MODEL、器なしなら NAME_ONLY
        assertEquals(ContentResult.DAMAGE_MODEL,
                new VanillaCommands("1.12.2").giveCustomItem("Steve", soap(), 1).result());
        assertTrue(new VanillaCommands("1.12.2").giveCustomItem("Steve", soap(), 1)
                .commands().get(0).contains("minecraft:wooden_shovel 1 42"));
        // 1.7.2〜1.8.9: 名前/lore/光沢のみ
        VanillaCommands.ContentCommand nameEra =
                new VanillaCommands("1.8.9").giveCustomItem("Steve", sword(), 1);
        assertEquals(ContentResult.NAME_ONLY, nameEra.result());
        assertTrue(nameEra.commands().get(0).contains("ench:[{id:34,lvl:1}],HideFlags:1"));
        // 1.7.2未満: 数値IDのみ
        VanillaCommands.ContentCommand legacy =
                new VanillaCommands("1.6.4").giveCustomItem("Steve", sword(), 2);
        assertEquals(ContentResult.BASE_ONLY, legacy.result());
        assertEquals("give Steve 276 2 0", legacy.commands().get(0));
        assertEquals("give Steve 341 1 0",
                new VanillaCommands("1.0.0").giveCustomItem("Steve", soap(), 1)
                        .commands().get(0));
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

        // 1.14〜1.19.3: 防具立て頭重ね
        VanillaCommands.ContentCommand headOverlay = new VanillaCommands("1.18.2")
                .placeCustomBlock(Location.overworld(1, 64, 2), block());
        assertEquals(ContentResult.BLOCK_WITH_OVERLAY, headOverlay.result());
        assertTrue(headOverlay.commands().get(1)
                .contains("summon minecraft:armor_stand"));
        assertTrue(headOverlay.commands().get(1).contains("ArmorItems:"));
        // 1.8〜1.13.2: 名前プレート
        VanillaCommands.ContentCommand nameplate = new VanillaCommands("1.12.2")
                .placeCustomBlock(Location.overworld(1, 64, 2), block());
        assertEquals(ContentResult.BLOCK_NAMEPLATE, nameplate.result());
        assertEquals("setblock 1 64 2 minecraft:slime_block 0",
                nameplate.commands().get(0));
        assertTrue(nameplate.commands().get(1).contains("CustomName:\"泡ブロック\""));
        // 1.7.2〜1.7.10: ベースが無いため代替（水色羊毛）で成立
        VanillaCommands.ContentCommand fallback = new VanillaCommands("1.7.10")
                .placeCustomBlock(Location.overworld(1, 64, 2), block());
        assertEquals(ContentResult.FALLBACK_BASE, fallback.result());
        assertEquals(List.of("setblock 1 64 2 minecraft:wool 3"),
                fallback.commands());
        // 1.7.2未満: setblock が無く UNSUPPORTED（何も送らない）
        VanillaCommands.ContentCommand unsupported = new VanillaCommands("1.6.4")
                .placeCustomBlock(Location.overworld(1, 64, 2), block());
        assertEquals(ContentResult.UNSUPPORTED, unsupported.result());
        assertTrue(unsupported.commands().isEmpty());

        VanillaCommands.ContentCommand summoned =
                modern.summonCustomMob(Location.overworld(0, 64, 0), slime(), java.util.Map.of());
        assertTrue(summoned.commands().get(0).startsWith("summon minecraft:slime 0 64 0 {"));
        assertTrue(summoned.commands().get(0).contains("generic.max_health"));
        assertTrue(summoned.commands().get(0).contains("Size:2"));
        assertTrue(summoned.commands().get(1).contains("effect give @e[tag="));
        // 1.13未満のエフェクトは ActiveEffects で付く（例外にしない）
        VanillaCommands.ContentCommand oldSummon = new VanillaCommands("1.12.2")
                .summonCustomMob(Location.overworld(0, 64, 0), slime(), java.util.Map.of());
        assertEquals(ContentResult.FULL, oldSummon.result());
        assertTrue(oldSummon.commands().get(0)
                .contains("ActiveEffects:[{Id:1b,Amplifier:0b,Duration:1200"),
                oldSummon.commands().get(0));
        // 1.11未満は旧エンティティ名、発光は1.9未満で PARTIAL
        VanillaCommands.ContentCommand legacySummon = new VanillaCommands("1.8.9")
                .summonCustomMob(Location.overworld(0, 64, 0), slime(), java.util.Map.of());
        assertEquals(ContentResult.PARTIAL, legacySummon.result());
        assertTrue(legacySummon.commands().get(0).startsWith("summon Slime 0 64 0 {"));
        assertFalse(legacySummon.commands().get(0).contains("Glowing"));
        // 1.4.2〜1.6.4: スポーンエッグ配布
        VanillaCommands.ContentCommand egg = new VanillaCommands("1.5.2")
                .summonCustomMob(Location.overworld(0, 64, 0), slime(), java.util.Map.of());
        assertEquals(ContentResult.SPAWN_EGG_ONLY, egg.result());
        assertEquals(List.of("give @p 383 1 55"), egg.commands());
        // 1.4.2未満: UNSUPPORTED
        VanillaCommands.ContentCommand noMob = new VanillaCommands("1.3.2")
                .summonCustomMob(Location.overworld(0, 64, 0), slime(), java.util.Map.of());
        assertEquals(ContentResult.UNSUPPORTED, noMob.result());
        assertTrue(noMob.commands().isEmpty());
        // 1.21.2以降の属性ID
        assertTrue(new VanillaCommands("1.21.4")
                .summonCustomMob(Location.overworld(0, 64, 0), slime(), java.util.Map.of())
                .commands().get(0).contains("minecraft:max_health"));
    }

    @Test
    void allSupportedVersions() {
        assertEquals(104, ContentSupport.SUPPORTED_VERSIONS.size());
        for (String version : ContentSupport.SUPPORTED_VERSIONS) {
            VanillaCommands commands = new VanillaCommands(version);
            ContentSupport support = ContentSupport.forVersion(version);
            // 例外ゼロで、結果が対応表と整合すること
            VanillaCommands.ContentCommand give =
                    commands.giveCustomItem("Steve", sword(), 1);
            VanillaCommands.ContentCommand place =
                    commands.placeCustomBlock(Location.overworld(1, 64, 2), block());
            VanillaCommands.ContentCommand summon = commands.summonCustomMob(
                    Location.overworld(0, 64, 0), slime(), java.util.Map.of());
            assertFalse(give.commands().isEmpty(), version);
            assertTrue(Set.of(support.item(), ContentResult.FALLBACK_BASE)
                    .contains(give.result()), version + " item " + give.result());
            assertTrue(Set.of(support.block(), ContentResult.FALLBACK_BASE)
                    .contains(place.result()), version + " block " + place.result());
            assertTrue(Set.of(support.mob(), ContentResult.PARTIAL,
                    ContentResult.MOB_FALLBACK).contains(summon.result()),
                    version + " mob " + summon.result());
            assertEquals(support.block() == ContentResult.UNSUPPORTED,
                    place.commands().isEmpty(), version + " block commands");
            assertEquals(support.mob() == ContentResult.UNSUPPORTED,
                    summon.commands().isEmpty(), version + " mob commands");
            // その版で効かない形式を送っていないこと
            String all = String.join("\n", give.commands())
                    + String.join("\n", place.commands())
                    + String.join("\n", summon.commands());
            if (!ContentSupport.atLeast(version, "1.14")) {
                assertFalse(all.contains("CustomModelData"), version);
            }
            if (!ContentSupport.atLeast(version, "1.21.4")) {
                assertFalse(all.contains("item_model"), version);
            }
            if (!ContentSupport.atLeast(version, "1.13")) {
                assertFalse(all.contains("effect give"), version);
            }
            if (!ContentSupport.atLeast(version, "1.11")) {
                assertFalse(all.contains("summon minecraft:"), version);
            }
            if (!ContentSupport.atLeast(version, "1.7.2")) {
                assertFalse(all.contains("summon"), version);
                assertFalse(all.contains("setblock"), version);
                assertTrue(give.commands().get(0).matches("give Steve \\d+ 1 \\d+"),
                        version + " " + give.commands());
            }
        }
        // pack_format の境界
        assertEquals(-1, ContentSupport.packFormatFor("1.5.2"));
        assertEquals(1, ContentSupport.packFormatFor("1.6.1"));
        assertEquals(22, ContentSupport.packFormatFor("1.20.4"));
    }

    @Test
    void packPerEra() throws Exception {
        // 1.12.2: damage predicate override＋textures/items 形式
        Path pack112 = tempDir.resolve("pack-1.12.2.zip");
        ContentPackBuilder.build(pack112, "1.12.2",
                List.of(sword(), soap()), List.of(block()), List.of(slime()), null);
        try (ZipFile zip = new ZipFile(pack112.toFile())) {
            String mcmeta = new String(zip.getInputStream(
                    zip.getEntry("pack.mcmeta")).readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(mcmeta.contains("\"pack_format\":3"), mcmeta);
            assertTrue(zip.getEntry(
                    "assets/awa-content/textures/items/bubble_sword.png") != null);
            String override = new String(zip.getInputStream(zip.getEntry(
                    "assets/minecraft/models/item/diamond_sword.json")).readAllBytes(),
                    StandardCharsets.UTF_8);
            assertTrue(override.contains("\"damaged\":1"), override);
            assertTrue(override.contains("awa-content:item/bubble_sword"), override);
            // 石鹸は器（木のシャベル）のモデルに override が付く
            assertTrue(zip.getEntry(
                    "assets/minecraft/models/item/wooden_shovel.json") != null);
        }
        // 1.7.10: モデルが無い時代は mcmeta のみ（mobテクスチャ未指定時）
        Path pack17 = tempDir.resolve("pack-1.7.10.zip");
        ContentPackBuilder.build(pack17, "1.7.10",
                List.of(sword()), List.of(block()), List.of(slime()), null);
        try (ZipFile zip = new ZipFile(pack17.toFile())) {
            assertEquals(1, zip.size());
            assertTrue(zip.getEntry("pack.mcmeta") != null);
        }
        // 1.6.1未満: パック自体が存在せず明示的に失敗する
        assertThrows(java.io.IOException.class, () -> ContentPackBuilder.build(
                tempDir.resolve("pack-1.5.2.zip"), "1.5.2",
                List.of(sword()), List.of(), List.of(), null));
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
        assertEquals(ContentResult.FULL, content.support().item());
        assertTrue(content.resourcePackSupported());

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
            assertTrue(zip.getEntry("assets/minecraft/models/item/diamond_sword.json") != null);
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

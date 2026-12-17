package io.detergentmc.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.detergentmc.api.BlockPos;
import io.detergentmc.api.BlockType;
import io.detergentmc.api.EntityType;
import io.detergentmc.api.GameMode;
import io.detergentmc.api.ItemStack;
import io.detergentmc.api.Location;
import io.detergentmc.api.Material;
import io.detergentmc.api.NamespacedKey;
import io.detergentmc.api.Weather;
import io.detergentmc.core.bridge.VanillaCommands;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** API第2弾（値型/World/Player操作/権限グループ/サービス/非同期）の検証。 */
class ApiV2Test {

    @TempDir
    Path tempDir;

    @Test
    void valueTypesAndMaterials() {
        assertEquals(Material.DIAMOND_SWORD, Material.fromId("minecraft:diamond_sword"));
        assertEquals(Material.STONE, Material.fromId("stone"));
        assertEquals(BlockType.CHERRY_LOG, BlockType.fromId("cherry_log"));
        assertEquals(EntityType.WARDEN, EntityType.fromId("minecraft:warden"));
        ItemStack item = ItemStack.of(Material.DIAMOND, 3).withDisplayName("宝");
        assertEquals("minecraft:diamond", item.materialId());
        assertTrue(item.hasMeta());
        assertEquals("awa-memo:remind", NamespacedKey.of("awa-memo", "remind").toString());
        assertEquals(new BlockPos(1, 64, -3), Location.overworld(1.5, 64.2, -2.5).blockPos());
    }

    @Test
    void vanillaCommandTranslationPerEra() {
        VanillaCommands modern = new VanillaCommands("1.20.4");
        assertEquals("tp Steve 10 64 -5 0 0",
                modern.teleport("Steve", Location.overworld(10, 64, -5)));
        assertEquals("give Steve minecraft:diamond 3",
                modern.give("Steve", ItemStack.of(Material.DIAMOND, 3)));
        assertTrue(modern.give("Steve",
                ItemStack.of(Material.DIAMOND).withDisplayName("宝")).contains("{display:{Name:"));
        assertEquals("gamemode creative Steve", modern.gameMode("Steve", GameMode.CREATIVE));
        assertEquals("data modify entity Steve Health set value 20f",
                modern.setHealth("Steve", 20));
        assertEquals("time set 1000", modern.setTime(Location.OVERWORLD, 1000));
        assertEquals("weather rain 60", modern.setWeather(Location.OVERWORLD, Weather.RAIN, 60));
        assertEquals("setblock 1 64 2 minecraft:stone",
                modern.setBlock(Location.OVERWORLD, new BlockPos(1, 64, 2), BlockType.STONE));
        assertEquals("execute in minecraft:the_nether run setblock 1 64 2 minecraft:stone",
                modern.setBlock(Location.NETHER, new BlockPos(1, 64, 2), BlockType.STONE));
        assertEquals("summon minecraft:zombie 0 64 0",
                modern.summon(EntityType.ZOMBIE, Location.overworld(0, 64, 0)));
        assertEquals("kill @e[type=minecraft:zombie]",
                modern.killEntities(Location.OVERWORLD, EntityType.ZOMBIE));

        VanillaCommands components = new VanillaCommands("1.21.4");
        assertTrue(components.give("Steve",
                ItemStack.of(Material.DIAMOND).withDisplayName("宝"))
                .contains("[minecraft:custom_name="));

        VanillaCommands legacy = new VanillaCommands("1.8.9");
        assertEquals("give Steve minecraft:diamond 1",
                legacy.give("Steve", ItemStack.of(Material.DIAMOND)));
        assertThrows(UnsupportedOperationException.class, () -> legacy.give("Steve",
                ItemStack.of(Material.DIAMOND).withDisplayName("宝")));
        assertThrows(UnsupportedOperationException.class, () -> legacy.setHealth("Steve", 20));
        assertThrows(UnsupportedOperationException.class,
                () -> legacy.setBlock(Location.NETHER, new BlockPos(0, 64, 0), BlockType.STONE));
        assertThrows(UnsupportedOperationException.class,
                () -> new VanillaCommands("1.6.4").title("Steve", "hi", null));

        assertTrue(new VanillaCommands("26.2").atLeast("1.21.11"));
        assertFalse(new VanillaCommands("1.20.4").atLeast("1.20.5"));
    }

    @Test
    void permissionGroupsAndWildcards() throws Exception {
        Path file = tempDir.resolve("detergentmc.yml");
        Files.writeString(file, """
                permissions:
                  ops: [Boss]
                  default: [awa.dice]
                  groups:
                    admin: ["awa.essentials.*"]
                    mod: [awa.essentials.tp, awa.essentials.heal]
                  players:
                    Steve: [admin]
                    Alex: [mod]
                """);
        BiPredicate<String, String> check =
                DetergentServer.permissionChecker(YamlConfig.load(file));
        assertTrue(check.test("Boss", "anything.at.all"));
        assertTrue(check.test("Steve", "awa.essentials.give"));
        assertTrue(check.test("Alex", "awa.essentials.tp"));
        assertFalse(check.test("Alex", "awa.essentials.give"));
        assertTrue(check.test("Guest", "awa.dice"));
        assertFalse(check.test("Guest", "awa.essentials.tp"));
        assertTrue(DetergentServer.matchesPermission(Set.of("awa.*"), "awa.essentials.tp"));
    }

    @Test
    void serviceRegistryAndAsyncScheduler() throws Exception {
        SimpleServiceRegistry registry = new SimpleServiceRegistry();
        registry.forBubble("provider").register(String.class, "hello");
        assertEquals("hello", registry.forBubble("consumer").get(String.class).orElseThrow());
        registry.unregisterAll("provider");
        assertTrue(registry.forBubble("consumer").get(String.class).isEmpty());

        BubbleScheduler scheduler = new BubbleScheduler("test");
        try {
            assertEquals(42, scheduler.supplyAsync(() -> 42).get(5, TimeUnit.SECONDS));
            List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
            scheduler.runAsync(() -> seen.add("done")).get(5, TimeUnit.SECONDS);
            assertEquals(List.of("done"), seen);
        } finally {
            scheduler.close();
        }
    }
}

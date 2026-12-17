package io.detergentmc.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.detergentmc.api.PlayerCommandEvent;
import io.detergentmc.api.ScheduledTask;
import io.detergentmc.core.bridge.PlayerLocaleStore;
import io.detergentmc.core.bridge.PlayerRegistry;
import io.detergentmc.core.bridge.VanillaPlayer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ビルド4のAPI拡張（onlinePlayers/broadcast/scheduler/権限/Config書き込み/展開）の検証。 */
class ApiExtensionTest {

    @TempDir
    Path tempDir;

    @Test
    void officialBubblesExtractOnceAndDoNotResurrectDeleted() throws Exception {
        Path bubbles = tempDir.resolve("bubbles");
        int first = OfficialBubbles.extractBundledBubbles(bubbles);
        // 同梱リソースがある環境では同梱数、無い環境では0。ある場合は再実行で増えない。
        if (first == 0) {
            return;
        }
        assertEquals(OfficialBubbles.BUNDLED_JARS.size(), first);
        for (String jar : OfficialBubbles.BUNDLED_JARS) {
            assertTrue(Files.exists(bubbles.resolve(jar)), jar);
        }
        // 削除しても復活しない
        Files.delete(bubbles.resolve("awa-dice-1.0.0.jar"));
        assertEquals(0, OfficialBubbles.extractBundledBubbles(bubbles));
        assertFalse(Files.exists(bubbles.resolve("awa-dice-1.0.0.jar")));
        // 既存ファイルは上書きしない
        Path memo = bubbles.resolve("awa-memo-1.0.0.jar");
        Files.writeString(memo, "user-replaced");
        Files.delete(bubbles.resolve(".official-bubbles.properties"));
        OfficialBubbles.extractBundledBubbles(bubbles);
        assertEquals("user-replaced", Files.readString(memo));
    }

    @Test
    void schedulerRunsLaterRepeatingAndCancel() throws Exception {
        BubbleScheduler scheduler = new BubbleScheduler("test");
        try {
            CountDownLatch latch = new CountDownLatch(1);
            scheduler.runLater(Duration.ofMillis(10), latch::countDown);
            assertTrue(latch.await(5, TimeUnit.SECONDS));

            CountDownLatch ticks = new CountDownLatch(3);
            ScheduledTask repeating = scheduler.runRepeating(
                    Duration.ZERO, Duration.ofMillis(10), ticks::countDown);
            assertTrue(ticks.await(5, TimeUnit.SECONDS));
            assertTrue(repeating.cancel());
            assertFalse(repeating.isPending());

            CountDownLatch never = new CountDownLatch(1);
            ScheduledTask cancelled = scheduler.runLater(Duration.ofSeconds(60), never::countDown);
            assertTrue(cancelled.cancel());
        } finally {
            scheduler.close();
        }
    }

    @Test
    void configSetSaveReload() throws Exception {
        Path file = tempDir.resolve("config.yml");
        YamlConfig config = YamlConfig.load(file);
        config.set("reminder.minutes", 15);
        config.set("welcome.enabled", false);
        config.save();
        YamlConfig reloaded = YamlConfig.load(file);
        assertEquals(15, reloaded.getInt("reminder.minutes", 30));
        assertFalse(reloaded.getBoolean("welcome.enabled", true));
        Files.writeString(file, "reminder:\n  minutes: 45\n");
        reloaded.reload();
        assertEquals(45, reloaded.getInt("reminder.minutes", 30));
    }

    @Test
    void permissionCheckerOpsAndDefaults() {
        YamlConfig config = new YamlConfig(Map.of("permissions", Map.of(
                "ops", List.of("Alice"),
                "default", List.of("awa.dice"))));
        BiPredicate<String, String> checker = DetergentServer.permissionChecker(config);
        assertTrue(checker.test("alice", "anything"));
        assertTrue(checker.test("Bob", "awa.dice"));
        assertFalse(checker.test("Bob", "awa.admin"));
    }

    @Test
    void onlinePlayersBroadcastAndKickUseRegistry() {
        List<String> sent = new ArrayList<>();
        PlayerRegistry registry = new PlayerRegistry(
                new PlayerLocaleStore(tempDir.resolve("locales.properties"), Locale.JAPANESE),
                Locale.JAPANESE, sent::add);
        VanillaPlayer alice = registry.getOrCreate("Alice", "");
        VanillaPlayer bob = registry.getOrCreate("Bob", "");
        CoreServer server = new CoreServer(new io.detergentmc.api.VersionAdapter() {
            public String minecraftVersion() { return "1.20.4"; }
            public int protocolVersion() { return 765; }
            public java.util.Optional<String> toMinecraftId(io.detergentmc.api.BlockType b) { return java.util.Optional.empty(); }
        });
        server.setPlayerRegistry(registry);
        assertEquals(2, server.onlinePlayers().size());
        assertTrue(server.getPlayer("alice").isPresent());
        assertTrue(alice.isOnline());
        server.broadcastMessage("hello");
        assertEquals(2, sent.size());
        alice.kick("bye");
        assertTrue(sent.stream().anyMatch(line -> line.equals("kick Alice bye")));
        registry.remove("Alice");
        assertFalse(alice.isOnline());
        assertEquals(1, server.onlinePlayers().size());
        assertTrue(bob.isOnline());
    }

    @Test
    void playerCommandEventIsCancellable() {
        PlayerCommandEvent event = new PlayerCommandEvent(null, "dice 20");
        assertFalse(event.isCancelled());
        event.setCancelled(true);
        assertTrue(event.isCancelled());
        assertEquals("dice 20", event.commandLine());
    }
}

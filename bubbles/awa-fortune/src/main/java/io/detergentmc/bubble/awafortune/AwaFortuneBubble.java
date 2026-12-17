package io.detergentmc.bubble.awafortune;

import io.detergentmc.api.Bubble;
import io.detergentmc.api.BubbleContext;
import io.detergentmc.api.Command;
import io.detergentmc.api.CommandSender;
import io.detergentmc.api.PlayerChatEvent;
import io.detergentmc.api.PlayerJoinEvent;
import io.detergentmc.api.Subscribe;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Properties;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AwaFortune - DetergentMC original Bubble.
 *
 * <p>泡占い: a small original plugin for DetergentMC.
 * <ul>
 *   <li>{@code /awa} tells today's fortune. The result is decided by the
 *       player's UUID and the date, so it stays the same all day and
 *       changes tomorrow.</li>
 *   <li>On join it counts visits (persisted in the data folder) and
 *       welcomes the player with their visit number.</li>
 *   <li>When chat mentions fortune-telling it hints at {@code /awa}
 *       (at most once a minute per player).</li>
 * </ul>
 */
public class AwaFortuneBubble implements Bubble {

    private static final String[] FORTUNES = {
            "大吉", "中吉", "小吉", "吉", "末吉", "凶"
    };
    private static final String[] FORTUNE_LINES = {
            "泡が大きく膨らむ日。新しいことを始めるのに向いています。",
            "泡がきれいに並ぶ日。協力するとうまくいきます。",
            "小さな泡が集まる日。細かい作業がはかどります。",
            "穏やかな泡の日。いつも通りが一番です。",
            "泡がゆっくり浮かぶ日。焦らず待つと良いことがあります。",
            "泡が割れやすい日。落下と溶岩にだけ気をつけて。",
    };
    private static final String[] LUCKY_ITEMS = {
            "石鹸", "バケツ", "ガラス瓶", "スポンジ", "シャボン玉", "水入りポーション"
    };
    private static final String[] LUCKY_COLORS = {
            "水色", "白", "薄紫", "ミント", "桜色", "金色"
    };

    private BubbleContext context;
    private final Properties visits = new Properties();
    private final ConcurrentHashMap<UUID, Long> lastHintAt = new ConcurrentHashMap<>();

    @Override
    public void onEnable(BubbleContext context) {
        this.context = context;
        loadVisits();
        context.commands().register(new Command() {
            @Override
            public String name() {
                return "awa";
            }

            @Override
            public String description() {
                return "今日の泡占い / Today's bubble fortune";
            }

            @Override
            public void execute(CommandSender sender, String[] args) {
                sender.sendMessage(fortuneFor(sender.name()));
            }
        });
        context.events().register(this);
        context.logger().info("AwaFortune enabled / 泡占いが有効になりました");
    }

    @Subscribe
    public void onPlayerJoin(PlayerJoinEvent event) {
        String key = event.player().uuid().toString();
        int count = Integer.parseInt(visits.getProperty(key, "0")) + 1;
        visits.setProperty(key, Integer.toString(count));
        saveVisits();
        if (context.config().getBoolean("welcome.enabled", true)) {
            if (count == 1) {
                event.player().sendMessage("○o。はじめまして、" + event.player().name()
                        + "さん。/awa で今日の泡占いができます。");
            } else {
                event.player().sendMessage("○o。おかえりなさい、" + event.player().name()
                        + "さん。" + count + "回目の来訪です。");
            }
        }
    }

    @Subscribe
    public void onPlayerChat(PlayerChatEvent event) {
        if (!context.config().getBoolean("chat-hint.enabled", true)) {
            return;
        }
        if (!event.message().contains("占い")) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = lastHintAt.get(event.player().uuid());
        if (last != null && now - last < 60_000) {
            return;
        }
        lastHintAt.put(event.player().uuid(), now);
        event.player().sendMessage("○o。占いなら /awa で今日の運勢が見られます。");
    }

    @Override
    public void onDisable() {
        saveVisits();
        if (context != null) {
            context.logger().info("AwaFortune disabled / 泡占いを終了しました");
        }
    }

    /** Today's fortune for a name: stable within the day, changes tomorrow. */
    static String fortuneFor(String name) {
        long seed = (name + "@" + LocalDate.now()).hashCode();
        Random random = new Random(seed);
        int index = random.nextInt(FORTUNES.length);
        String item = LUCKY_ITEMS[random.nextInt(LUCKY_ITEMS.length)];
        String color = LUCKY_COLORS[random.nextInt(LUCKY_COLORS.length)];
        return "○o。今日の泡占い【" + FORTUNES[index] + "】" + FORTUNE_LINES[index]
                + " ラッキーアイテム: " + item + " / ラッキーカラー: " + color;
    }

    private Path visitsFile() {
        return context.dataFolder().resolve("visits.properties");
    }

    private void loadVisits() {
        Path file = visitsFile();
        if (!Files.exists(file)) {
            return;
        }
        try (InputStream in = Files.newInputStream(file)) {
            visits.load(in);
        } catch (IOException e) {
            context.logger().warning("AwaFortune: could not load visits: " + e.getMessage());
        }
    }

    private void saveVisits() {
        if (context == null) {
            return;
        }
        try {
            Files.createDirectories(context.dataFolder());
            try (OutputStream out = Files.newOutputStream(visitsFile())) {
                visits.store(out, "AwaFortune visit counts");
            }
        } catch (IOException e) {
            context.logger().warning("AwaFortune: could not save visits: " + e.getMessage());
        }
    }
}

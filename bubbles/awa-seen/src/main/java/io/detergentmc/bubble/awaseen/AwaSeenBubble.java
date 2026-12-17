package io.detergentmc.bubble.awaseen;

import io.detergentmc.api.Bubble;
import io.detergentmc.api.BubbleContext;
import io.detergentmc.api.Command;
import io.detergentmc.api.CommandSender;
import io.detergentmc.api.PlayerJoinEvent;
import io.detergentmc.api.PlayerLeaveEvent;
import io.detergentmc.api.Subscribe;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AwaSeen: 最終ログインと累計プレイ時間の記録。
 * /seen <名前> で接続中かどうか・最終ログイン・累計時間を表示し、
 * /playtime で自分の累計時間を表示する。
 */
public class AwaSeenBubble implements Bubble {

    private static final DateTimeFormatter FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private BubbleContext context;
    private final Properties records = new Properties();
    private final Map<String, Long> sessionStart = new ConcurrentHashMap<>();

    @Override
    public void onEnable(BubbleContext context) {
        this.context = context;
        load();
        context.commands().register(new Command() {
            @Override public String name() { return "seen"; }
            @Override public String description() { return "最終ログイン確認 / Last seen"; }
            @Override public void execute(CommandSender sender, String[] args) {
                if (args.length < 1) {
                    sender.sendMessage("使い方: /seen <名前>");
                    return;
                }
                sender.sendMessage(seenText(args[0]));
            }
        });
        context.commands().register(new Command() {
            @Override public String name() { return "playtime"; }
            @Override public String description() { return "累計プレイ時間 / Total playtime"; }
            @Override public void execute(CommandSender sender, String[] args) {
                long total = totalMillis(sender.name().toLowerCase())
                        + currentSessionMillis(sender.name().toLowerCase());
                sender.sendMessage(sender.name() + "さんの累計プレイ時間: " + formatDuration(total));
            }
        });
        context.events().register(this);
        context.logger().info("AwaSeen enabled / 記録が有効になりました");
    }

    @Subscribe
    public void onPlayerJoin(PlayerJoinEvent event) {
        String key = event.player().name().toLowerCase();
        sessionStart.put(key, System.currentTimeMillis());
        records.setProperty(key + ".lastJoin", Long.toString(System.currentTimeMillis()));
        save();
    }

    @Subscribe
    public void onPlayerLeave(PlayerLeaveEvent event) {
        String key = event.player().name().toLowerCase();
        long session = currentSessionMillis(key);
        sessionStart.remove(key);
        records.setProperty(key + ".totalMillis",
                Long.toString(totalMillis(key) + session));
        records.setProperty(key + ".lastLeave", Long.toString(System.currentTimeMillis()));
        save();
    }

    @Override
    public void onDisable() {
        sessionStart.keySet().forEach(key -> {
            records.setProperty(key + ".totalMillis",
                    Long.toString(totalMillis(key) + currentSessionMillis(key)));
        });
        save();
    }

    private String seenText(String name) {
        String key = name.toLowerCase();
        boolean online = context.server().getPlayer(name).isPresent();
        String lastLeave = records.getProperty(key + ".lastLeave");
        String lastJoin = records.getProperty(key + ".lastJoin");
        if (!online && lastLeave == null && lastJoin == null) {
            return name + "さんの記録はまだありません。";
        }
        StringBuilder text = new StringBuilder(name).append("さんは");
        if (online) {
            text.append("現在接続中です。");
        } else if (lastLeave != null) {
            text.append("オフラインです。最終退出: ")
                    .append(FORMAT.format(Instant.ofEpochMilli(Long.parseLong(lastLeave))))
                    .append("。");
        } else {
            text.append("オフラインです。");
        }
        long total = totalMillis(key) + currentSessionMillis(key);
        text.append("累計プレイ時間: ").append(formatDuration(total));
        return text.toString();
    }

    private long totalMillis(String key) {
        try {
            return Long.parseLong(records.getProperty(key + ".totalMillis", "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private long currentSessionMillis(String key) {
        Long start = sessionStart.get(key);
        return start == null ? 0 : System.currentTimeMillis() - start;
    }

    static String formatDuration(long millis) {
        Duration duration = Duration.ofMillis(millis);
        long hours = duration.toHours();
        long minutes = duration.toMinutesPart();
        if (hours > 0) {
            return hours + "時間" + minutes + "分";
        }
        return minutes + "分";
    }

    private Path recordsFile() {
        return context.dataFolder().resolve("seen.properties");
    }

    private void load() {
        Path file = recordsFile();
        if (!Files.exists(file)) {
            return;
        }
        try (InputStream in = Files.newInputStream(file)) {
            records.load(in);
        } catch (IOException e) {
            context.logger().warning("AwaSeen: could not load records: " + e.getMessage());
        }
    }

    private void save() {
        if (context == null) {
            return;
        }
        try {
            Files.createDirectories(context.dataFolder());
            try (OutputStream out = Files.newOutputStream(recordsFile())) {
                records.store(out, "AwaSeen records");
            }
        } catch (IOException e) {
            context.logger().warning("AwaSeen: could not save records: " + e.getMessage());
        }
    }
}

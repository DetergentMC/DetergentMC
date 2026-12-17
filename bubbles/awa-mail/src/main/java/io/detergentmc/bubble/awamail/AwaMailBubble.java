package io.detergentmc.bubble.awamail;

import io.detergentmc.api.Bubble;
import io.detergentmc.api.BubbleContext;
import io.detergentmc.api.Command;
import io.detergentmc.api.CommandSender;
import io.detergentmc.api.Player;
import io.detergentmc.api.PlayerJoinEvent;
import io.detergentmc.api.Subscribe;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AwaMail: オフラインでも届く手紙。
 * /mail send <相手> <本文> で送り、相手が接続中ならその場で通知、
 * オフラインなら次回参加時に配送する。/mail list で未読確認。
 */
public class AwaMailBubble implements Bubble {

    private static final DateTimeFormatter FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private BubbleContext context;
    private final Map<String, List<String>> unread = new ConcurrentHashMap<>();

    @Override
    public void onEnable(BubbleContext context) {
        this.context = context;
        loadAll();
        context.commands().register(new Command() {
            @Override public String name() { return "mail"; }
            @Override public String description() { return "手紙の送信・確認 / Offline mail"; }
            @Override public void execute(CommandSender sender, String[] args) {
                handle(sender, args);
            }
        });
        context.events().register(this);
        context.logger().info("AwaMail enabled / 手紙が有効になりました");
    }

    private void handle(CommandSender sender, String[] args) {
        if (args.length >= 1 && args[0].equalsIgnoreCase("list")) {
            List<String> list = unread.getOrDefault(sender.name().toLowerCase(), List.of());
            sender.sendMessage(list.isEmpty()
                    ? "未読の手紙はありません。"
                    : "未読の手紙が" + list.size() + "通あります。再参加時に配送されます。");
            return;
        }
        if (args.length < 3 || !args[0].equalsIgnoreCase("send")) {
            sender.sendMessage("使い方: /mail send <相手> <本文> | /mail list");
            return;
        }
        String target = args[1];
        String body = String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length));
        String key = target.toLowerCase();
        List<String> list = unread.computeIfAbsent(key, k -> new ArrayList<>());
        int max = context.config().getInt("max-unread", 20);
        if (list.size() >= max) {
            sender.sendMessage(target + "さんの未読が上限（" + max + "通）に達しています。");
            return;
        }
        list.add(LocalDateTime.now().format(FORMAT) + " " + sender.name() + "さんから: " + body);
        save(key);
        sender.sendMessage(target + "さんへ手紙を送りました。");
        context.server().getPlayer(target).ifPresent(player ->
                player.sendMessage("○o。" + sender.name() + "さんから手紙が届いています（未読"
                        + list.size() + "通）。再参加時に配送されます。"));
    }

    @Subscribe
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.player();
        String key = player.name().toLowerCase();
        List<String> list = unread.remove(key);
        if (list == null || list.isEmpty()) {
            return;
        }
        save(key);
        player.sendMessage("○o。手紙が" + list.size() + "通届いています:");
        list.forEach(line -> player.sendMessage("✉ " + line));
    }

    private Path mailDir() {
        return context.dataFolder().resolve("mail");
    }

    private void loadAll() {
        try {
            Files.createDirectories(mailDir());
            try (var stream = Files.list(mailDir())) {
                for (Path file : stream.filter(f -> f.toString().endsWith(".txt")).toList()) {
                    String key = file.getFileName().toString().replace(".txt", "");
                    unread.put(key, new ArrayList<>(
                            Files.readAllLines(file, StandardCharsets.UTF_8)));
                }
            }
        } catch (IOException e) {
            context.logger().warning("AwaMail: could not load mail: " + e.getMessage());
        }
    }

    private void save(String key) {
        try {
            Files.createDirectories(mailDir());
            Path file = mailDir().resolve(key + ".txt");
            List<String> list = unread.getOrDefault(key, List.of());
            if (list.isEmpty()) {
                Files.deleteIfExists(file);
            } else {
                Files.write(file, list, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            context.logger().warning("AwaMail: could not save mail: " + e.getMessage());
        }
    }
}

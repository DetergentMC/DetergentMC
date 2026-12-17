package io.detergentmc.bubble.awamemo;

import io.detergentmc.api.Bubble;
import io.detergentmc.api.BubbleContext;
import io.detergentmc.api.Command;
import io.detergentmc.api.CommandSender;
import io.detergentmc.api.Player;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AwaMemo: プレイヤーごとのメモ。
 * /memo add <本文>、/memo list、/memo clear。
 * メモは dataFolder/memos/<名前>.txt に保存し、設定間隔で
 * メモのある接続中プレイヤーへ件数をリマインドする（Scheduler使用）。
 */
public class AwaMemoBubble implements Bubble {

    private BubbleContext context;
    private final Map<String, List<String>> memos = new ConcurrentHashMap<>();

    @Override
    public void onEnable(BubbleContext context) {
        this.context = context;
        loadAll();
        context.commands().register(new Command() {
            @Override public String name() { return "memo"; }
            @Override public String description() { return "メモの追加・一覧・削除 / Personal memos"; }
            @Override public void execute(CommandSender sender, String[] args) {
                handle(sender, args);
            }
        });
        int minutes = context.config().getInt("reminder.minutes", 30);
        if (minutes > 0) {
            context.scheduler().runRepeating(
                    Duration.ofMinutes(minutes), Duration.ofMinutes(minutes), this::remind);
        }
        context.logger().info("AwaMemo enabled / メモが有効になりました");
    }

    private void handle(CommandSender sender, String[] args) {
        if (args.length == 0) {
            sender.sendMessage("使い方: /memo add <本文> | /memo list | /memo clear");
            return;
        }
        String key = sender.name().toLowerCase();
        switch (args[0].toLowerCase()) {
            case "add" -> {
                if (args.length < 2) {
                    sender.sendMessage("使い方: /memo add <本文>");
                    return;
                }
                List<String> list = memos.computeIfAbsent(key, k -> new ArrayList<>());
                int max = context.config().getInt("max-memos", 50);
                if (list.size() >= max) {
                    sender.sendMessage("メモが上限（" + max + "件）に達しています。/memo clear で消してください。");
                    return;
                }
                String text = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
                list.add(text);
                save(key);
                sender.sendMessage("メモしました（" + list.size() + "件目）: " + text);
            }
            case "list" -> {
                List<String> list = memos.getOrDefault(key, List.of());
                if (list.isEmpty()) {
                    sender.sendMessage("メモはまだありません。/memo add <本文> で追加できます。");
                } else {
                    sender.sendMessage("メモ一覧（" + list.size() + "件）:");
                    for (int i = 0; i < list.size(); i++) {
                        sender.sendMessage((i + 1) + ". " + list.get(i));
                    }
                }
            }
            case "clear" -> {
                memos.remove(key);
                save(key);
                sender.sendMessage("メモを全部消しました。");
            }
            default -> sender.sendMessage("使い方: /memo add <本文> | /memo list | /memo clear");
        }
    }

    private void remind() {
        for (Player player : context.server().onlinePlayers()) {
            List<String> list = memos.get(player.name().toLowerCase());
            if (list != null && !list.isEmpty()) {
                player.sendMessage("○o。メモが" + list.size() + "件あります。/memo list で確認できます。");
            }
        }
    }

    private Path memoDir() {
        return context.dataFolder().resolve("memos");
    }

    private void loadAll() {
        try {
            Files.createDirectories(memoDir());
            try (var stream = Files.list(memoDir())) {
                for (Path file : stream.filter(f -> f.toString().endsWith(".txt")).toList()) {
                    String key = file.getFileName().toString().replace(".txt", "");
                    memos.put(key, new ArrayList<>(
                            Files.readAllLines(file, StandardCharsets.UTF_8)));
                }
            }
        } catch (IOException e) {
            context.logger().warning("AwaMemo: could not load memos: " + e.getMessage());
        }
    }

    private void save(String key) {
        try {
            Files.createDirectories(memoDir());
            Path file = memoDir().resolve(key + ".txt");
            List<String> list = memos.getOrDefault(key, List.of());
            if (list.isEmpty()) {
                Files.deleteIfExists(file);
            } else {
                Files.write(file, list, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            context.logger().warning("AwaMemo: could not save memos: " + e.getMessage());
        }
    }
}

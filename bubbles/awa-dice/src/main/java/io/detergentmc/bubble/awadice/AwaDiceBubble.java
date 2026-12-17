package io.detergentmc.bubble.awadice;

import io.detergentmc.api.Bubble;
import io.detergentmc.api.BubbleContext;
import io.detergentmc.api.Command;
import io.detergentmc.api.CommandSender;
import java.util.Random;

/**
 * AwaDice: 遊び系コマンド。
 * /dice [面数]、/coin、/janken <グー|チョキ|パー>。
 * サイコロとコインの結果は設定により全員へブロードキャストする。
 */
public class AwaDiceBubble implements Bubble {

    private static final String[] HANDS = {"グー", "チョキ", "パー"};

    private BubbleContext context;
    private final Random random = new Random();

    @Override
    public void onEnable(BubbleContext context) {
        this.context = context;
        context.commands().register(command("dice", "サイコロ / Dice", this::dice));
        context.commands().register(command("coin", "コイン投げ / Coin flip",
                (sender, args) -> announce(sender,
                        sender.name() + "さんのコイン: " + (random.nextBoolean() ? "表" : "裏"))));
        context.commands().register(command("janken", "じゃんけん / Rock-paper-scissors", this::janken));
        context.logger().info("AwaDice enabled / サイコロが有効になりました");
    }

    private interface Handler {
        void run(CommandSender sender, String[] args);
    }

    private Command command(String name, String description, Handler handler) {
        return new Command() {
            @Override public String name() { return name; }
            @Override public String description() { return description; }
            @Override public void execute(CommandSender sender, String[] args) {
                handler.run(sender, args);
            }
        };
    }

    private void dice(CommandSender sender, String[] args) {
        int faces = 6;
        if (args.length >= 1) {
            try {
                faces = Integer.parseInt(args[0]);
            } catch (NumberFormatException e) {
                sender.sendMessage("使い方: /dice [面数]（例: /dice 20）");
                return;
            }
        }
        int max = context.config().getInt("max-faces", 1000);
        if (faces < 2 || faces > max) {
            sender.sendMessage("面数は2〜" + max + "で指定してください。");
            return;
        }
        int result = random.nextInt(faces) + 1;
        announce(sender, sender.name() + "さんの" + faces + "面サイコロ: " + result);
    }

    private void janken(CommandSender sender, String[] args) {
        if (args.length < 1) {
            sender.sendMessage("使い方: /janken <グー|チョキ|パー>");
            return;
        }
        int player = handIndex(args[0]);
        if (player < 0) {
            sender.sendMessage("グー・チョキ・パーのどれかを指定してください。");
            return;
        }
        int cpu = random.nextInt(3);
        String outcome;
        if (player == cpu) {
            outcome = "あいこ";
        } else if ((player + 1) % 3 == cpu) {
            outcome = sender.name() + "さんの勝ち";
        } else {
            outcome = "泡の勝ち";
        }
        sender.sendMessage("じゃんけん: " + sender.name() + "さん=" + HANDS[player]
                + " / 泡=" + HANDS[cpu] + " → " + outcome);
    }

    private int handIndex(String text) {
        return switch (text) {
            case "グー", "ぐー", "rock" -> 0;
            case "チョキ", "ちょき", "scissors" -> 1;
            case "パー", "ぱー", "paper" -> 2;
            default -> -1;
        };
    }

    private void announce(CommandSender sender, String message) {
        if (context.config().getBoolean("broadcast.enabled", true)
                && !context.server().onlinePlayers().isEmpty()) {
            context.server().broadcastMessage("○o。" + message);
            if (!sender.isPlayer()) {
                sender.sendMessage(message);
            }
        } else {
            sender.sendMessage(message);
        }
    }
}

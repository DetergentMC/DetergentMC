package io.detergentmc.bubble.awaessentials;

import io.detergentmc.api.Bubble;
import io.detergentmc.api.BubbleContext;
import io.detergentmc.api.Command;
import io.detergentmc.api.CommandSender;
import io.detergentmc.api.GameMode;
import io.detergentmc.api.ItemStack;
import io.detergentmc.api.Location;
import io.detergentmc.api.Material;
import io.detergentmc.api.Player;
import io.detergentmc.api.Weather;
import java.util.Optional;

/**
 * AwaEssentials: APIの実演を兼ねた管理コマンド集。
 * /tp、/give、/time（query含む）、/weather、/gamemode、/heal、/feed、
 * /title、取得系の /whereami、/health、/blockinfo。
 * 各コマンドは権限 awa.essentials.&lt;名前&gt; が必要
 * （detergentmc.yml の permissions で付与。コンソールは全権限）。
 */
public class AwaEssentialsBubble implements Bubble {

    private BubbleContext context;

    @Override
    public void onEnable(BubbleContext context) {
        this.context = context;
        register("tp", "テレポート / Teleport", "awa.essentials.tp", this::tp);
        register("give", "アイテム付与 / Give item", "awa.essentials.give", this::give);
        register("time", "時刻設定 / Set time", "awa.essentials.time", this::time);
        register("weather", "天候設定 / Set weather", "awa.essentials.weather", this::weather);
        register("gamemode", "ゲームモード / Game mode", "awa.essentials.gamemode", this::gamemode);
        register("heal", "体力回復 / Heal", "awa.essentials.heal", this::heal);
        register("feed", "空腹回復 / Feed", "awa.essentials.feed", this::feed);
        register("title", "タイトル表示 / Show title", "awa.essentials.title", this::title);
        register("whereami", "現在位置 / Current location", "awa.essentials.whereami", this::whereami);
        register("health", "体力・空腹度 / Health and food", "awa.essentials.health", this::health);
        register("blockinfo", "ブロック照会 / Block info", "awa.essentials.blockinfo", this::blockinfo);
        context.logger().info("AwaEssentials enabled / 管理コマンドが有効になりました");
    }

    private interface Handler {
        void run(CommandSender sender, String[] args);
    }

    private void register(String name, String description, String permission, Handler handler) {
        context.commands().register(new Command() {
            @Override public String name() { return name; }
            @Override public String description() { return description; }
            @Override public void execute(CommandSender sender, String[] args) {
                if (!sender.hasPermission(permission)) {
                    sender.sendMessage("権限がありません（" + permission + "）。");
                    return;
                }
                try {
                    handler.run(sender, args);
                } catch (UnsupportedOperationException e) {
                    sender.sendMessage("このバージョンでは使えません: " + e.getMessage());
                }
            }
        });
    }

    private Optional<Player> target(CommandSender sender, String[] args, int index) {
        if (args.length > index) {
            Optional<Player> player = context.server().getPlayer(args[index]);
            if (player.isEmpty()) {
                sender.sendMessage("プレイヤーが見つかりません: " + args[index]);
            }
            return player;
        }
        if (sender.player().isEmpty()) {
            sender.sendMessage("対象プレイヤーを指定してください。");
        }
        return sender.player();
    }

    private void tp(CommandSender sender, String[] args) {
        // /tp <x> <y> <z> または /tp <player> <x> <y> <z>
        int offset = args.length == 4 ? 1 : 0;
        if (args.length != 3 && args.length != 4) {
            sender.sendMessage("使い方: /tp [プレイヤー] <x> <y> <z>");
            return;
        }
        Optional<Player> player = offset == 1 ? target(sender, args, 0) : sender.player();
        if (player.isEmpty()) {
            sender.sendMessage("対象プレイヤーを指定してください。");
            return;
        }
        try {
            double x = Double.parseDouble(args[offset]);
            double y = Double.parseDouble(args[offset + 1]);
            double z = Double.parseDouble(args[offset + 2]);
            player.get().teleport(Location.overworld(x, y, z));
            sender.sendMessage(player.get().name() + " をテレポートしました。");
        } catch (NumberFormatException e) {
            sender.sendMessage("座標は数値で指定してください。");
        }
    }

    private void give(CommandSender sender, String[] args) {
        // /give <素材> [個数] または /give <player> <素材> [個数]
        if (args.length < 1) {
            sender.sendMessage("使い方: /give [プレイヤー] <素材> [個数]（例: /give diamond 3）");
            return;
        }
        boolean hasPlayer = context.server().getPlayer(args[0]).isPresent();
        int offset = hasPlayer ? 1 : 0;
        if (args.length <= offset) {
            sender.sendMessage("使い方: /give [プレイヤー] <素材> [個数]");
            return;
        }
        Optional<Player> player = hasPlayer ? target(sender, args, 0) : sender.player();
        if (player.isEmpty()) {
            sender.sendMessage("対象プレイヤーを指定してください。");
            return;
        }
        int amount = 1;
        if (args.length > offset + 1) {
            try {
                amount = Integer.parseInt(args[offset + 1]);
            } catch (NumberFormatException e) {
                sender.sendMessage("個数は数値で指定してください。");
                return;
            }
        }
        Material material = Material.fromId(args[offset]);
        ItemStack item = material != null
                ? ItemStack.of(material, amount)
                : ItemStack.ofId(args[offset], amount);
        player.get().giveItem(item);
        sender.sendMessage(player.get().name() + " に " + item.materialId() + " x" + amount + " を渡しました。");
    }

    private void time(CommandSender sender, String[] args) {
        if (args.length < 1) {
            sender.sendMessage("使い方: /time <day|night|noon|midnight|tick数|query>");
            return;
        }
        if (args[0].equalsIgnoreCase("query")) {
            context.server().overworld().ifPresentOrElse(
                    world -> world.timeAsync().whenComplete((ticks, error) ->
                            sender.sendMessage(error != null
                                    ? "時刻を取得できません: " + rootMessage(error)
                                    : "現在の時刻: " + ticks + " tick")),
                    () -> sender.sendMessage("ワールドがまだ使えません。"));
            return;
        }
        long ticks = switch (args[0].toLowerCase()) {
            case "day" -> 1000L;
            case "noon" -> 6000L;
            case "night" -> 13000L;
            case "midnight" -> 18000L;
            default -> {
                try {
                    yield Long.parseLong(args[0]);
                } catch (NumberFormatException e) {
                    yield -1L;
                }
            }
        };
        if (ticks < 0) {
            sender.sendMessage("使い方: /time <day|night|noon|midnight|tick数>");
            return;
        }
        context.server().overworld().ifPresentOrElse(
                world -> {
                    world.setTime(ticks);
                    sender.sendMessage("時刻を設定しました。");
                },
                () -> sender.sendMessage("ワールドがまだ使えません。"));
    }

    private void weather(CommandSender sender, String[] args) {
        Weather weather = args.length >= 1 ? Weather.fromId(args[0]) : null;
        if (weather == null) {
            sender.sendMessage("使い方: /weather <clear|rain|thunder>");
            return;
        }
        context.server().overworld().ifPresentOrElse(
                world -> {
                    world.setWeather(weather);
                    sender.sendMessage("天候を " + weather.id() + " にしました。");
                },
                () -> sender.sendMessage("ワールドがまだ使えません。"));
    }

    private void gamemode(CommandSender sender, String[] args) {
        GameMode mode = args.length >= 1 ? GameMode.fromId(args[0]) : null;
        if (mode == null) {
            sender.sendMessage("使い方: /gamemode <survival|creative|adventure|spectator> [プレイヤー]");
            return;
        }
        target(sender, args, 1).ifPresent(player -> {
            player.setGameMode(mode);
            sender.sendMessage(player.name() + " を " + mode.id() + " にしました。");
        });
    }

    private void heal(CommandSender sender, String[] args) {
        target(sender, args, 0).ifPresent(player -> {
            player.setHealth(20.0);
            sender.sendMessage(player.name() + " の体力を回復しました。");
        });
    }

    private void feed(CommandSender sender, String[] args) {
        target(sender, args, 0).ifPresent(player -> {
            player.setFoodLevel(20);
            sender.sendMessage(player.name() + " の空腹を回復しました。");
        });
    }

    private void whereami(CommandSender sender, String[] args) {
        target(sender, args, 0).ifPresent(player -> player.locationAsync()
                .whenComplete((loc, error) -> sender.sendMessage(error != null
                        ? "位置を取得できません: " + rootMessage(error)
                        : player.name() + " は " + loc.world() + " ("
                                + String.format("%.1f, %.1f, %.1f", loc.x(), loc.y(), loc.z())
                                + ") yaw=" + String.format("%.0f", loc.yaw())
                                + " pitch=" + String.format("%.0f", loc.pitch()))));
    }

    private void health(CommandSender sender, String[] args) {
        target(sender, args, 0).ifPresent(player -> player.healthAsync()
                .thenCombine(player.foodLevelAsync(),
                        (health, food) -> player.name() + " 体力 " + health + " / 空腹度 " + food)
                .whenComplete((text, error) -> sender.sendMessage(error != null
                        ? "取得できません: " + rootMessage(error) : text)));
    }

    private void blockinfo(CommandSender sender, String[] args) {
        if (args.length < 3) {
            sender.sendMessage("使い方: /blockinfo <x> <y> <z>");
            return;
        }
        try {
            int x = Integer.parseInt(args[0]);
            int y = Integer.parseInt(args[1]);
            int z = Integer.parseInt(args[2]);
            context.server().overworld().ifPresentOrElse(
                    world -> world.getBlockAsync(new io.detergentmc.api.BlockPos(x, y, z))
                            .whenComplete((info, error) -> sender.sendMessage(error != null
                                    ? "ブロックを取得できません: " + rootMessage(error)
                                    : info.identified()
                                            ? "(" + x + ", " + y + ", " + z + ") は " + info.blockId()
                                            : "(" + x + ", " + y + ", " + z + ") は候補外のブロックです")),
                    () -> sender.sendMessage("ワールドがまだ使えません。"));
        } catch (NumberFormatException e) {
            sender.sendMessage("座標は整数で指定してください。");
        }
    }

    private static String rootMessage(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null
                && (cause instanceof java.util.concurrent.CompletionException
                        || cause instanceof java.util.concurrent.ExecutionException)) {
            cause = cause.getCause();
        }
        return cause.getMessage() == null ? cause.toString() : cause.getMessage();
    }

    private void title(CommandSender sender, String[] args) {
        if (args.length < 1) {
            sender.sendMessage("使い方: /title <文>（接続中の全員へ表示）");
            return;
        }
        String text = String.join(" ", args);
        context.server().onlinePlayers().forEach(player -> player.sendTitle(text, null));
        sender.sendMessage("タイトルを表示しました。");
    }
}

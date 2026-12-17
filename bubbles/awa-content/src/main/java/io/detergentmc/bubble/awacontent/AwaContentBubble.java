package io.detergentmc.bubble.awacontent;

import io.detergentmc.api.Bubble;
import io.detergentmc.api.BubbleContext;
import io.detergentmc.api.Command;
import io.detergentmc.api.CommandSender;
import io.detergentmc.api.EntityType;
import io.detergentmc.api.Location;
import io.detergentmc.api.Material;
import io.detergentmc.api.NamespacedKey;
import io.detergentmc.api.Player;
import io.detergentmc.api.content.ContentRegistry;
import io.detergentmc.api.content.ContentResult;
import io.detergentmc.api.content.ContentSupport;
import io.detergentmc.api.content.CustomBlock;
import io.detergentmc.api.content.CustomItem;
import io.detergentmc.api.content.CustomMob;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import javax.imageio.ImageIO;

/**
 * AwaContent: カスタムコンテンツAPIの実演バブル。
 *
 * <p>新しいアイテム3種（泡の剣・石鹸・泡の杖）、ブロック2種
 * （泡ブロック・石鹸ブロック）、mob2種（泡スライム・石鹸ゴーレム）を
 * 登録する。同じコードで1.0.0〜26.2の全バージョンで成立し、
 * 見た目の手段は版ごとに自動で切り替わる（CustomModelData /
 * 耐久値モデル / 名前・光沢 / 数値ID、docs/CONTENT.md）。
 * 本物の新ID追加ではない。テクスチャはコード生成PNG（素材流用なし）。
 *
 * <p>コマンド: /awacontent give|place|summon|list（権限 awa.content.admin）。
 * place/summon は座標指定: /awacontent place &lt;id&gt; &lt;x&gt; &lt;y&gt; &lt;z&gt;
 */
public class AwaContentBubble implements Bubble {

    private static final String NS = "awa-content";
    private BubbleContext context;

    @Override
    public void onEnable(BubbleContext context) {
        this.context = context;
        ContentRegistry content = context.content();

        content.registerItem(CustomItem.builder(key("bubble_sword"))
                .displayName("泡の剣")
                .lore(List.of("○o。泡をまとった剣", "DetergentMC カスタムアイテム"))
                .baseMaterial(Material.DIAMOND_SWORD)
                .customModelData(1001)
                .baseModelParent("minecraft:item/handheld")
                .glint(true)
                .texturePng(swordPng())
                .build());
        content.registerItem(CustomItem.builder(key("soap"))
                .displayName("石鹸")
                .lore(List.of("よく泡立つ石鹸"))
                .baseMaterialId("minecraft:slime_ball")
                // 1.9〜1.13.2 は耐久のある器（木のシャベル）で見た目切替
                .fallbackBaseMaterialId("minecraft:wooden_shovel")
                .customModelData(1002)
                .texturePng(soapPng())
                .build());
        content.registerItem(CustomItem.builder(key("bubble_wand"))
                .displayName("泡の杖")
                .lore(List.of("振ると泡が出る（気がする）"))
                .baseMaterial(Material.STICK)
                .fallbackBaseMaterialId("minecraft:wooden_sword")
                .customModelData(1003)
                .baseModelParent("minecraft:item/handheld")
                .glint(true)
                .texturePng(wandPng())
                .build());

        content.registerBlock(CustomBlock.builder(key("bubble_block"))
                .displayName("泡ブロック")
                .baseBlockId("minecraft:slime_block")
                // スライムブロックが無い1.8未満では水色羊毛
                .fallbackBaseBlockId("minecraft:light_blue_wool")
                .customModelData(2001)
                .texturePng(bubbleBlockPng())
                .build());
        content.registerBlock(CustomBlock.builder(key("soap_block"))
                .displayName("石鹸ブロック")
                .baseBlockId("minecraft:white_concrete")
                // 白コンクリートが無い1.12未満ではクォーツブロック
                .fallbackBaseBlockId("minecraft:quartz_block")
                .customModelData(2002)
                .texturePng(soapBlockPng())
                .build());

        content.registerMob(CustomMob.builder(key("bubble_slime"))
                .displayName("泡スライム")
                .baseEntity(EntityType.SLIME)
                .maxHealth(30)
                .size(2)
                .glowing(true)
                .effects(List.of(new CustomMob.Effect("minecraft:speed", 9999, 0)))
                .build());
        content.registerMob(CustomMob.builder(key("soap_golem"))
                .displayName("石鹸ゴーレム")
                .baseEntity(EntityType.IRON_GOLEM)
                .fallbackBaseEntityId("minecraft:zombie")
                .maxHealth(200)
                .effects(List.of(new CustomMob.Effect("minecraft:resistance", 9999, 0)))
                .equipment(new CustomMob.Equipment(
                        NS + ":soap", null, null, null, null, null))
                .build());

        context.commands().register(new Command() {
            @Override public String name() { return "awacontent"; }
            @Override public String description() {
                return "Custom content demo / カスタムコンテンツ実演";
            }
            @Override public void execute(CommandSender sender, String[] args) {
                handle(sender, args);
            }
        });
        ContentSupport support = content.support();
        context.logger().info("AwaContent enabled: 3 items, 2 blocks, 2 mobs. "
                + "Support on " + support.version() + ": item=" + support.item()
                + " block=" + support.block() + " mob=" + support.mob()
                + " packFormat=" + support.packFormat()
                + ". Resource pack: " + content.resourcePackPath());
    }

    private static NamespacedKey key(String key) {
        return NamespacedKey.of(NS, key);
    }

    private void handle(CommandSender sender, String[] args) {
        if (!sender.hasPermission("awa.content.admin")) {
            sender.sendMessage("権限がありません（awa.content.admin）。");
            return;
        }
        ContentRegistry content = context.content();
        try {
            if (args.length >= 1 && args[0].equals("list")) {
                ContentSupport support = content.support();
                sender.sendMessage("対応レベル（" + support.version() + "）: アイテム="
                        + support.item() + " ブロック=" + support.block()
                        + " mob=" + support.mob()
                        + " pack_format=" + support.packFormat());
                sender.sendMessage("アイテム: " + content.items().stream()
                        .map(i -> i.id().toString()).toList());
                sender.sendMessage("ブロック: " + content.blocks().stream()
                        .map(b -> b.id().toString()).toList());
                sender.sendMessage("mob: " + content.mobs().stream()
                        .map(m -> m.id().toString()).toList());
                sender.sendMessage("リソースパック: " + content.resourcePackPath());
                return;
            }
            if (args.length >= 2 && args[0].equals("give")) {
                Optional<Player> player = sender.player();
                if (player.isEmpty()) {
                    sender.sendMessage("プレイヤーから実行してください。");
                    return;
                }
                int amount = args.length >= 3 ? Integer.parseInt(args[2]) : 1;
                ContentResult result = content.give(player.get(), parseId(args[1]), amount);
                sender.sendMessage("渡しました（" + result + "）。見た目にはリソースパック適用が必要です。");
                return;
            }
            if (args.length >= 5 && (args[0].equals("place") || args[0].equals("summon"))) {
                Location loc = Location.overworld(
                        Double.parseDouble(args[2]),
                        Double.parseDouble(args[3]),
                        Double.parseDouble(args[4]));
                ContentResult result = args[0].equals("place")
                        ? content.placeBlock(loc, parseId(args[1]))
                        : content.spawnMob(loc, parseId(args[1]));
                sender.sendMessage("実行しました（" + result + "）。");
                return;
            }
            sender.sendMessage("使い方: /awacontent list | give <id> [個数] | "
                    + "place <id> <x> <y> <z> | summon <id> <x> <y> <z>");
            sender.sendMessage("id例: bubble_sword, soap, bubble_block, bubble_slime");
        } catch (IllegalArgumentException | UnsupportedOperationException e) {
            sender.sendMessage("エラー: " + e.getMessage());
        }
    }

    private static NamespacedKey parseId(String text) {
        return text.contains(":") ? NamespacedKey.parse(text) : key(text);
    }

    // ---- コード生成テクスチャ（16x16、素材流用なし） ----

    private static byte[] png(java.util.function.Consumer<Graphics2D> draw) {
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        draw.accept(g);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "png", out);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static byte[] swordPng() {
        return png(g -> {
            g.setColor(new Color(120, 200, 255));
            for (int i = 0; i < 10; i++) {
                g.fillRect(3 + i, 12 - i, 2, 2);
            }
            g.setColor(new Color(255, 255, 255, 220));
            g.drawOval(9, 1, 5, 5);
            g.drawOval(5, 5, 4, 4);
            g.setColor(new Color(90, 60, 30));
            g.fillRect(1, 13, 3, 2);
        });
    }

    private static byte[] soapPng() {
        return png(g -> {
            g.setColor(new Color(255, 240, 245));
            g.fillRoundRect(2, 5, 12, 7, 4, 4);
            g.setColor(new Color(255, 170, 200));
            g.drawRoundRect(2, 5, 12, 7, 4, 4);
            g.setColor(new Color(255, 255, 255, 230));
            g.drawOval(10, 1, 4, 4);
            g.drawOval(4, 2, 3, 3);
        });
    }

    private static byte[] wandPng() {
        return png(g -> {
            g.setColor(new Color(90, 60, 30));
            for (int i = 0; i < 9; i++) {
                g.fillRect(2 + i, 13 - i, 2, 2);
            }
            g.setColor(new Color(160, 220, 255, 230));
            g.drawOval(9, 0, 6, 6);
            g.drawOval(6, 4, 4, 4);
        });
    }

    private static byte[] bubbleBlockPng() {
        return png(g -> {
            g.setColor(new Color(140, 210, 255));
            g.fillRect(0, 0, 16, 16);
            g.setColor(new Color(255, 255, 255, 220));
            g.drawOval(1, 1, 6, 6);
            g.drawOval(8, 4, 7, 7);
            g.drawOval(3, 9, 5, 5);
            g.drawOval(11, 11, 4, 4);
        });
    }

    private static byte[] soapBlockPng() {
        return png(g -> {
            g.setColor(new Color(255, 245, 248));
            g.fillRect(0, 0, 16, 16);
            g.setColor(new Color(255, 180, 205));
            g.drawRect(0, 0, 15, 15);
            g.drawRect(3, 3, 9, 9);
            g.setColor(new Color(255, 255, 255, 230));
            g.drawOval(10, 1, 4, 4);
            g.drawOval(1, 10, 4, 4);
        });
    }
}

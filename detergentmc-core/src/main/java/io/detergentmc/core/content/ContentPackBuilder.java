package io.detergentmc.core.content;

import io.detergentmc.api.content.CustomBlock;
import io.detergentmc.api.content.CustomItem;
import io.detergentmc.api.content.CustomMob;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;

/**
 * 登録済みカスタムコンテンツからリソースパックzipを生成する。
 *
 * <p>生成物（内部サーバーのバージョンに合わせた pack_format）:
 * <ul>
 *   <li>pack.mcmeta</li>
 *   <li>アイテム: assets/&lt;ns&gt;/models/item/&lt;key&gt;.json＋
 *       textures/item/&lt;key&gt;.png、ベース素材モデルへの
 *       custom_model_data override（1.14〜1.21.3用）、
 *       assets/&lt;ns&gt;/items/&lt;key&gt;.json（1.21.4以降のitem_model用）</li>
 *   <li>ブロック: assets/&lt;ns&gt;/models/block/&lt;key&gt;.json（cube_all）＋
 *       textures/block/&lt;key&gt;.png、アイテム形モデル＋items定義。
 *       ベースブロックのblockstateは上書きしない（全個体の見た目が
 *       変わってしまうため。設置時の見た目はdisplay重ねが担う）</li>
 *   <li>mob: entityTexturePath 指定時のみ
 *       assets/minecraft/textures/entity/ 配下へ上書きテクスチャ
 *       （その種の全個体に効く点に注意）</li>
 * </ul>
 * テクスチャ未指定の場合はidから決まる単色＋泡模様のPNGを生成する。
 * 配信は行わない（docs/CONTENT.md）。
 */
public final class ContentPackBuilder {

    private ContentPackBuilder() {
    }

    /** 内部サーバーバージョン → pack_format（対応バージョン表の値）。 */
    static int packFormatFor(String minecraftVersion) {
        // 新しい順に判定する。26.x は 1.21 より新しい扱い。
        String[][] table = {
            {"26.2", "88"}, {"26.1", "84"}, {"1.21.11", "75"},
            {"1.21.9", "69"}, {"1.21.7", "64"}, {"1.21.6", "63"},
            {"1.21.5", "55"}, {"1.21.4", "46"}, {"1.21.2", "42"},
            {"1.21", "34"}, {"1.20.5", "32"}, {"1.20.3", "22"},
            {"1.20.2", "18"}, {"1.20", "15"}, {"1.19.4", "13"},
            {"1.19.3", "12"}, {"1.19", "9"}, {"1.18", "8"},
            {"1.17", "7"}, {"1.16.2", "6"}, {"1.15", "5"},
            {"1.13", "4"}, {"1.11", "3"}, {"1.9", "2"}, {"1.6", "1"},
        };
        for (String[] row : table) {
            if (compare(minecraftVersion, row[0]) >= 0) {
                return Integer.parseInt(row[1]);
            }
        }
        return 1;
    }

    private static int compare(String a, String b) {
        int[] ka = key(a);
        int[] kb = key(b);
        for (int i = 0; i < ka.length; i++) {
            if (ka[i] != kb[i]) {
                return Integer.compare(ka[i], kb[i]);
            }
        }
        return 0;
    }

    private static int[] key(String version) {
        String[] parts = version.trim().split("\\.");
        int[] nums = new int[3];
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            try {
                nums[i] = Integer.parseInt(parts[i].replaceAll("[^0-9].*$", ""));
            } catch (NumberFormatException e) {
                nums[i] = 0;
            }
        }
        if (nums[0] >= 26) {
            return new int[] {2, nums[0], nums[1]};
        }
        return new int[] {1, nums[1], nums[2]};
    }

    /**
     * パックを生成して output へ書く。textureResolver は
     * textureResource 指定のPNGをバブルjar等から読むための関数
     * （読めなければ null → プレースホルダ生成）。
     */
    public static Path build(Path output, String minecraftVersion,
            List<CustomItem> items, List<CustomBlock> blocks, List<CustomMob> mobs,
            java.util.function.Function<String, byte[]> textureResolver) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        int format = packFormatFor(minecraftVersion);
        entries.put("pack.mcmeta", ("{\"pack\":{\"pack_format\":" + format
                + ",\"description\":\"DetergentMC custom content\"}}")
                .getBytes(StandardCharsets.UTF_8));

        // ベース素材ごとの override 集約（同じ素材のモデルファイルを1つに）
        Map<String, StringBuilder> overridesByBase = new LinkedHashMap<>();
        Map<String, String> parentByBase = new LinkedHashMap<>();

        for (CustomItem item : items) {
            String ns = item.id().namespace();
            String key = item.id().key();
            entries.put("assets/" + ns + "/textures/item/" + key + ".png",
                    texture(item.texturePng(), item.textureResource(),
                            textureResolver, item.id().toString()));
            entries.put("assets/" + ns + "/models/item/" + key + ".json",
                    ("{\"parent\":\"" + item.baseModelParent()
                            + "\",\"textures\":{\"layer0\":\"" + ns + ":item/" + key + "\"}}")
                            .getBytes(StandardCharsets.UTF_8));
            entries.put("assets/" + ns + "/items/" + key + ".json",
                    ("{\"model\":{\"type\":\"minecraft:model\",\"model\":\""
                            + item.modelId() + "\"}}").getBytes(StandardCharsets.UTF_8));
            String base = item.baseMaterialId();
            overridesByBase.computeIfAbsent(base, b -> new StringBuilder())
                    .append(overridesByBase.get(base).length() == 0 ? "" : ",")
                    .append("{\"predicate\":{\"custom_model_data\":")
                    .append(item.customModelData())
                    .append("},\"model\":\"").append(item.modelId()).append("\"}");
            parentByBase.putIfAbsent(base, item.baseModelParent());
        }

        for (CustomBlock block : blocks) {
            String ns = block.id().namespace();
            String key = block.id().key();
            entries.put("assets/" + ns + "/textures/block/" + key + ".png",
                    texture(block.texturePng(), block.textureResource(),
                            textureResolver, block.id().toString()));
            entries.put("assets/" + ns + "/models/block/" + key + ".json",
                    ("{\"parent\":\"minecraft:block/cube_all\",\"textures\":{\"all\":\""
                            + ns + ":block/" + key + "\"}}").getBytes(StandardCharsets.UTF_8));
            entries.put("assets/" + ns + "/models/item/" + key + ".json",
                    ("{\"parent\":\"" + block.modelId() + "\"}")
                            .getBytes(StandardCharsets.UTF_8));
            entries.put("assets/" + ns + "/items/" + key + ".json",
                    ("{\"model\":{\"type\":\"minecraft:model\",\"model\":\""
                            + block.itemModelId() + "\"}}").getBytes(StandardCharsets.UTF_8));
            // display重ねのアイテム形はベースブロックのアイテムに
            // custom_model_data を付けるため、override も生成する。
            String base = block.baseBlockId();
            overridesByBase.computeIfAbsent(base, b -> new StringBuilder())
                    .append(overridesByBase.get(base).length() == 0 ? "" : ",")
                    .append("{\"predicate\":{\"custom_model_data\":")
                    .append(block.customModelData())
                    .append("},\"model\":\"").append(block.itemModelId()).append("\"}");
            parentByBase.putIfAbsent(base, "minecraft:item/generated");
        }

        for (Map.Entry<String, StringBuilder> e : overridesByBase.entrySet()) {
            String basePath = e.getKey().substring(e.getKey().indexOf(':') + 1);
            String baseNs = e.getKey().substring(0, e.getKey().indexOf(':'));
            // バニラ素材のモデルを上書きする。親とlayer0はベース素材の
            // 既定（generated系）を想定する。剣等のhandheld素材では
            // parentが変わるため、登録側の baseModelParent を使う。
            String json = "{\"parent\":\"" + parentByBase.get(e.getKey())
                    + "\",\"textures\":{\"layer0\":\"" + baseNs + ":item/" + basePath
                    + "\"},\"overrides\":[" + e.getValue() + "]}";
            entries.put("assets/" + baseNs + "/models/item/" + basePath + ".json",
                    json.getBytes(StandardCharsets.UTF_8));
        }

        for (CustomMob mob : mobs) {
            if (mob.entityTexturePath() != null && mob.texturePng() != null) {
                entries.put("assets/minecraft/textures/entity/"
                        + mob.entityTexturePath() + ".png", mob.texturePng());
            }
        }

        Files.createDirectories(output.toAbsolutePath().getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(output))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        // server.properties の resource-pack-sha1 用
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest(Files.readAllBytes(output));
            Files.writeString(output.resolveSibling(output.getFileName() + ".sha1"),
                    HexFormat.of().formatHex(digest) + "\n", StandardCharsets.UTF_8);
        } catch (NoSuchAlgorithmException ignored) {
            // SHA-1は常に存在する
        }
        return output;
    }

    private static byte[] texture(byte[] png, String resource,
            java.util.function.Function<String, byte[]> resolver, String seed)
            throws IOException {
        if (png != null) {
            return png;
        }
        if (resource != null && resolver != null) {
            byte[] resolved = resolver.apply(resource);
            if (resolved != null) {
                return resolved;
            }
        }
        return placeholderPng(seed);
    }

    /** idから決まる単色＋泡模様の16x16 PNG（コード生成、素材流用なし）。 */
    static byte[] placeholderPng(String seed) throws IOException {
        int hash = seed.hashCode();
        Color base = Color.getHSBColor(((hash & 0xFFFF) / 65535f), 0.45f, 0.9f);
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setColor(base);
        g.fillRect(0, 0, 16, 16);
        g.setColor(new Color(255, 255, 255, 200));
        // 泡っぽい円を決定的に配置
        java.util.Random random = new java.util.Random(hash);
        for (int i = 0; i < 6; i++) {
            int r = 2 + random.nextInt(4);
            int x = random.nextInt(16 - r);
            int y = random.nextInt(16 - r);
            g.drawOval(x, y, r, r);
        }
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}

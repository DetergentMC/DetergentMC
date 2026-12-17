package io.detergentmc.core.content;

import io.detergentmc.api.content.ContentSupport;
import io.detergentmc.api.content.CustomBlock;
import io.detergentmc.api.content.CustomItem;
import io.detergentmc.api.content.CustomMob;
import io.detergentmc.core.bridge.LegacyIds;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;

/**
 * 登録済みカスタムコンテンツからリソースパックzipを生成する。
 * 内部サーバーのバージョンに合わせ、pack_format とモデル形式の
 * 世代差を吸収する（docs/CONTENT.md）:
 * <ul>
 *   <li>1.21.4以降: items定義（item_model）＋モデル</li>
 *   <li>1.14〜1.21.3: CustomModelData override</li>
 *   <li>1.9〜1.13.2: 耐久値モデルoverride（damage predicate。
 *       器に耐久があるアイテムのみ。1.13未満は textures/items 形式）</li>
 *   <li>1.8〜1.8.9: モデルは生成するが override が無いため
 *       アイテム見た目は切り替わらない（名前/loreが主）</li>
 *   <li>1.6.1〜1.7.10: モデル自体が無いため mobテクスチャ上書きのみ</li>
 *   <li>1.6.1未満: リソースパックが存在しないため生成不可（例外）</li>
 * </ul>
 * ベースブロックのblockstateは上書きしない（全個体の見た目が
 * 変わってしまうため。設置時の見た目は重ね表示が担う）。
 * テクスチャ未指定の場合はidから決まる単色＋泡模様のPNGを生成する。
 * 配信は行わない（docs/CONTENT.md）。
 */
public final class ContentPackBuilder {

    private ContentPackBuilder() {
    }

    /** 内部サーバーバージョン → pack_format。1.6.1未満は -1。 */
    static int packFormatFor(String minecraftVersion) {
        return ContentSupport.packFormatFor(minecraftVersion);
    }

    private record OverrideEntry(double sortKey, String json) {
    }

    /**
     * パックを生成して output へ書く。textureResolver は
     * textureResource 指定のPNGをバブルjar等から読むための関数
     * （読めなければ null → プレースホルダ生成）。
     *
     * @throws IOException リソースパックが存在しない版（1.6.1未満）の場合を含む
     */
    public static Path build(Path output, String minecraftVersion,
            List<CustomItem> items, List<CustomBlock> blocks, List<CustomMob> mobs,
            java.util.function.Function<String, byte[]> textureResolver) throws IOException {
        int format = packFormatFor(minecraftVersion);
        if (format < 0) {
            throw new IOException("resource packs do not exist before Minecraft "
                    + "1.6.1 (server is " + minecraftVersion + ")");
        }
        boolean modelsExist = ContentSupport.atLeast(minecraftVersion, "1.8");
        boolean modernPaths = ContentSupport.atLeast(minecraftVersion, "1.13");
        String itemTextureDir = modernPaths ? "item" : "items";
        String blockTextureDir = modernPaths ? "block" : "blocks";

        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("pack.mcmeta", ("{\"pack\":{\"pack_format\":" + format
                + ",\"description\":\"DetergentMC custom content\"}}")
                .getBytes(StandardCharsets.UTF_8));

        // ベース素材ごとの override 集約（同じ素材のモデルファイルを1つに）
        Map<String, List<OverrideEntry>> overridesByBase = new LinkedHashMap<>();
        Map<String, String> parentByBase = new LinkedHashMap<>();
        Map<String, String> layer0ByBase = new LinkedHashMap<>();

        if (modelsExist) {
            for (CustomItem item : items) {
                String ns = item.id().namespace();
                String key = item.id().key();
                entries.put("assets/" + ns + "/textures/" + itemTextureDir
                        + "/" + key + ".png",
                        texture(item.texturePng(), item.textureResource(),
                                textureResolver, item.id().toString()));
                entries.put("assets/" + ns + "/models/item/" + key + ".json",
                        ("{\"parent\":\"" + parentFor(item.baseModelParent(),
                                minecraftVersion)
                                + "\",\"textures\":{\"layer0\":\"" + ns + ":"
                                + itemTextureDir + "/" + key + "\"}}")
                                .getBytes(StandardCharsets.UTF_8));
                if (ContentSupport.atLeast(minecraftVersion, "1.21.4")) {
                    entries.put("assets/" + ns + "/items/" + key + ".json",
                            ("{\"model\":{\"type\":\"minecraft:model\",\"model\":\""
                                    + item.modelId() + "\"}}")
                                    .getBytes(StandardCharsets.UTF_8));
                }
                LegacyIds.ItemBase base = LegacyIds.resolveItemBase(
                        item.baseMaterialId(), item.fallbackBaseMaterialId(),
                        minecraftVersion);
                addOverride(overridesByBase, parentByBase, layer0ByBase,
                        minecraftVersion, base.resolved(), item.customModelData(),
                        item.modelId(), item.baseModelParent());
            }

            for (CustomBlock block : blocks) {
                String ns = block.id().namespace();
                String key = block.id().key();
                entries.put("assets/" + ns + "/textures/" + blockTextureDir
                        + "/" + key + ".png",
                        texture(block.texturePng(), block.textureResource(),
                                textureResolver, block.id().toString()));
                entries.put("assets/" + ns + "/models/block/" + key + ".json",
                        ("{\"parent\":\"minecraft:block/cube_all\",\"textures\":"
                                + "{\"all\":\"" + ns + ":" + blockTextureDir
                                + "/" + key + "\"}}")
                                .getBytes(StandardCharsets.UTF_8));
                entries.put("assets/" + ns + "/models/item/" + key + ".json",
                        ("{\"parent\":\"" + block.modelId() + "\"}")
                                .getBytes(StandardCharsets.UTF_8));
                if (ContentSupport.atLeast(minecraftVersion, "1.21.4")) {
                    entries.put("assets/" + ns + "/items/" + key + ".json",
                            ("{\"model\":{\"type\":\"minecraft:model\",\"model\":\""
                                    + block.itemModelId() + "\"}}")
                                    .getBytes(StandardCharsets.UTF_8));
                }
                // 重ね表示のアイテム形はベースブロックのアイテムに
                // CustomModelData を付けるため、override も生成する
                // （1.14〜1.21.3。それ以前は名前プレート等で override 不要）。
                if (ContentSupport.atLeast(minecraftVersion, "1.14")
                        && !ContentSupport.atLeast(minecraftVersion, "1.21.4")) {
                    LegacyIds.ResolvedMaterial base = LegacyIds.resolveMaterial(
                            block.baseBlockId(), minecraftVersion,
                            block.fallbackBaseBlockId());
                    addOverride(overridesByBase, parentByBase, layer0ByBase,
                            minecraftVersion, base, block.customModelData(),
                            block.itemModelId(), "minecraft:item/generated");
                }
            }

            for (Map.Entry<String, List<OverrideEntry>> e
                    : overridesByBase.entrySet()) {
                List<OverrideEntry> overrides = new ArrayList<>(e.getValue());
                // damage predicate は「最後に一致した override」が勝つため
                // 閾値の昇順に並べる（CustomModelData は sortKey=0 で順不同可）
                overrides.sort(Comparator.comparingDouble(OverrideEntry::sortKey));
                StringBuilder json = new StringBuilder();
                json.append("{\"parent\":\"")
                        .append(parentFor(parentByBase.get(e.getKey()),
                                minecraftVersion))
                        .append("\",\"textures\":{\"layer0\":\"")
                        .append(layer0ByBase.get(e.getKey()))
                        .append("\"},\"overrides\":[");
                for (int i = 0; i < overrides.size(); i++) {
                    if (i > 0) {
                        json.append(',');
                    }
                    json.append(overrides.get(i).json());
                }
                json.append("]}");
                entries.put(e.getKey(), json.toString()
                        .getBytes(StandardCharsets.UTF_8));
            }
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

    /**
     * 世代に応じた override を1件追加する。
     * 1.14〜1.21.3: custom_model_data predicate。
     * 1.9〜1.13.2: damage predicate（器に耐久がある場合のみ）。
     * それ以外（1.8以前・1.21.4以降）は override を作らない。
     */
    private static void addOverride(
            Map<String, List<OverrideEntry>> overridesByBase,
            Map<String, String> parentByBase,
            Map<String, String> layer0ByBase,
            String minecraftVersion,
            LegacyIds.ResolvedMaterial base,
            int customModelData,
            String modelId,
            String baseModelParent) {
        boolean cmdEra = ContentSupport.atLeast(minecraftVersion, "1.14")
                && !ContentSupport.atLeast(minecraftVersion, "1.21.4");
        boolean damageEra = ContentSupport.atLeast(minecraftVersion, "1.9")
                && !ContentSupport.atLeast(minecraftVersion, "1.14");
        if (!cmdEra && !(damageEra && base.damageable())) {
            return;
        }
        boolean modernPaths = ContentSupport.atLeast(minecraftVersion, "1.13");
        String baseFileName = modernPaths || base.entry() == null
                ? base.id() : base.entry().legacyName();
        String path = "assets/minecraft/models/item/" + baseFileName + ".json";
        String layer0 = modernPaths
                ? "minecraft:item/" + base.id()
                : "minecraft:items/" + baseFileName;
        String json;
        double sortKey;
        if (cmdEra) {
            json = "{\"predicate\":{\"custom_model_data\":" + customModelData
                    + "},\"model\":\"" + modelId + "\"}";
            sortKey = 0;
        } else {
            String threshold = LegacyIds.damagePredicateFor(
                    customModelData, base.entry().durability());
            json = "{\"predicate\":{\"damaged\":1,\"damage\":" + threshold
                    + "},\"model\":\"" + modelId + "\"}";
            sortKey = Double.parseDouble(threshold);
        }
        overridesByBase.computeIfAbsent(path, p -> new ArrayList<>())
                .add(new OverrideEntry(sortKey, json));
        parentByBase.putIfAbsent(path, baseModelParent);
        layer0ByBase.putIfAbsent(path, layer0);
    }

    /** 1.8 では item/handheld・item/generated が無く builtin/generated を使う。 */
    private static String parentFor(String baseModelParent, String minecraftVersion) {
        if (!ContentSupport.atLeast(minecraftVersion, "1.9")
                && (baseModelParent.endsWith("item/handheld")
                        || baseModelParent.endsWith("item/generated"))) {
            return "builtin/generated";
        }
        return baseModelParent;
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

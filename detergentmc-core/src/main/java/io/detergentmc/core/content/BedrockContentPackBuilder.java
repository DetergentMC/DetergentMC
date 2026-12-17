package io.detergentmc.core.content;

import io.detergentmc.api.content.CustomBlock;
import io.detergentmc.api.content.CustomItem;
import io.detergentmc.api.content.CustomMob;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * カスタムコンテンツ定義（1つ）から Bedrock Edition 用リソースパック
 * （.mcpack = zip）を自動生成する。Java用パック（ContentPackBuilder）と
 * 同じ定義・同じテクスチャPNGから両形式へ展開する内部変換。
 *
 * <p>BE側の現実: JavaのCustomModelData/item_modelに相当する
 * 「ベースアイテムの見た目だけ差し替える」仕組みはBEに無い。
 * 本パックは item_texture.json / terrain_texture.json に
 * カスタムテクスチャを登録し、テクスチャ実体を同梱する。
 * BEクライアントで実際に見た目が変わるのは、サーバーが
 * カスタムアイテムID（behavior pack側の定義）を配った場合で、
 * 現時点のDetergentMCはそこまで配らない。つまりBEプレイヤーには
 * ベース素材＋表示名で成立し、壊れた表示にはならない。
 * パック自体は将来のBEカスタムアイテム配布と、手動導入用に生成する。
 */
public final class BedrockContentPackBuilder {

    private BedrockContentPackBuilder() {
    }

    /** BEパック内のテクスチャキー（item_texture.json等のキー）。 */
    public static String textureKey(String namespace, String key) {
        return "detergentmc_" + namespace.replace('-', '_')
                + "_" + key.replace('-', '_').replace('/', '_');
    }

    public static Path build(Path output, List<CustomItem> items,
            List<CustomBlock> blocks, List<CustomMob> mobs,
            Function<String, byte[]> textureResolver) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        StringBuilder itemTexture = new StringBuilder();
        StringBuilder terrainTexture = new StringBuilder();
        for (CustomItem item : items) {
            String key = textureKey(item.id().namespace(), item.id().key());
            entries.put("textures/items/" + key + ".png",
                    texture(item.texturePng(), item.textureResource(),
                            textureResolver, item.id().toString()));
            appendEntry(itemTexture, key, "textures/items/" + key);
        }
        for (CustomBlock block : blocks) {
            String key = textureKey(block.id().namespace(), block.id().key());
            entries.put("textures/blocks/" + key + ".png",
                    texture(block.texturePng(), block.textureResource(),
                            textureResolver, block.id().toString()));
            appendEntry(terrainTexture, key, "textures/blocks/" + key);
        }
        for (CustomMob mob : mobs) {
            if (mob.texturePng() != null) {
                String key = textureKey(mob.id().namespace(), mob.id().key());
                entries.put("textures/entity/" + key + ".png", mob.texturePng());
            }
        }
        entries.put("textures/item_texture.json", json(
                "resource_pack_name", "detergentmc_content",
                "texture_name", "atlas.items", itemTexture));
        entries.put("textures/terrain_texture.json", json(
                "resource_pack_name", "detergentmc_content",
                "texture_name", "atlas.terrain", terrainTexture));
        entries.put("manifest.json", manifest().getBytes(StandardCharsets.UTF_8));
        entries.put("texts/ja_JP.lang", lang(items, blocks, mobs)
                .getBytes(StandardCharsets.UTF_8));
        entries.put("texts/en_US.lang", lang(items, blocks, mobs)
                .getBytes(StandardCharsets.UTF_8));
        if (output.getParent() != null) {
            Files.createDirectories(output.getParent());
        }
        try (ZipOutputStream zip = new ZipOutputStream(
                Files.newOutputStream(output))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        return output;
    }

    private static void appendEntry(StringBuilder sb, String key, String path) {
        if (sb.length() > 0) {
            sb.append(',');
        }
        sb.append('"').append(key).append("\":{\"textures\":\"")
                .append(path).append("\"}");
    }

    private static byte[] json(String k1, String v1, String k2, String v2,
            StringBuilder textureData) {
        return ("{\"" + k1 + "\":\"" + v1 + "\",\"" + k2 + "\":\"" + v2
                + "\",\"texture_data\":{" + textureData + "}}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String manifest() {
        UUID header = UUID.nameUUIDFromBytes(
                "detergentmc-content-bedrock".getBytes(StandardCharsets.UTF_8));
        UUID module = UUID.nameUUIDFromBytes(
                "detergentmc-content-bedrock-module"
                        .getBytes(StandardCharsets.UTF_8));
        return "{\"format_version\":2,\"header\":{"
                + "\"name\":\"DetergentMC Content\","
                + "\"description\":\"Custom content generated by DetergentMC\","
                + "\"uuid\":\"" + header + "\",\"version\":[1,0,0],"
                + "\"min_engine_version\":[1,16,0]},\"modules\":[{"
                + "\"type\":\"resources\",\"uuid\":\"" + module
                + "\",\"version\":[1,0,0]}]}";
    }

    private static String lang(List<CustomItem> items,
            List<CustomBlock> blocks, List<CustomMob> mobs) {
        StringBuilder sb = new StringBuilder();
        items.forEach(i -> sb.append("item.")
                .append(textureKey(i.id().namespace(), i.id().key()))
                .append(".name=")
                .append(i.displayName() != null ? i.displayName() : i.id().key())
                .append('\n'));
        blocks.forEach(b -> sb.append("tile.")
                .append(textureKey(b.id().namespace(), b.id().key()))
                .append(".name=")
                .append(b.displayName() != null ? b.displayName() : b.id().key())
                .append('\n'));
        mobs.forEach(m -> sb.append("entity.")
                .append(textureKey(m.id().namespace(), m.id().key()))
                .append(".name=")
                .append(m.displayName() != null ? m.displayName() : m.id().key())
                .append('\n'));
        return sb.toString();
    }

    private static byte[] texture(byte[] png, String resource,
            Function<String, byte[]> resolver, String seed) throws IOException {
        if (png != null) {
            return png;
        }
        if (resource != null && resolver != null) {
            byte[] resolved = resolver.apply(resource);
            if (resolved != null) {
                return resolved;
            }
        }
        return ContentPackBuilder.placeholderPng(seed);
    }
}

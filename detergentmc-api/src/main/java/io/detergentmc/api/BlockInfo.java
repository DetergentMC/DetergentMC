package io.detergentmc.api;

import java.util.Optional;

/**
 * {@link World#getBlockAsync(BlockPos)} の結果。
 *
 * <p>{@code blockId} はバニラのブロックID（例: {@code "minecraft:stone"}）。
 * 1.13以降は {@link BlockType} の候補を順に照合する方式のため、
 * 候補に無いブロック（例: かまど）では特定できず {@code blockId} が
 * null、{@code type} が空になる（ダミーのIDは返さない）。
 * 1.7.2〜1.12.2は失敗応答に実際のIDが含まれるため、候補外でも
 * {@code blockId} は返る（旧ID形式の場合がある。例: 草ブロックは
 * {@code minecraft:grass}）。
 *
 * <p>ブロック状態プロパティ（向き・水没等）は取得できない。
 */
public record BlockInfo(String world, BlockPos pos, String blockId, Optional<BlockType> type) {

    public BlockInfo {
        if (type == null) {
            type = Optional.empty();
        }
    }

    /** ブロック種別を特定できたか。 */
    public boolean identified() {
        return blockId != null;
    }
}

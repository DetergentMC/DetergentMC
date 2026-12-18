package io.detergentmc.api.content;

import java.util.List;

/**
 * カスタムコンテンツのバージョン別対応表（機械判定用）。
 *
 * <p>対応する全バージョン（1.0.0〜26.3、104バージョン名）について、
 * アイテム/ブロック/mobそれぞれの再現度レベルとリソースパックの
 * pack_format を返す。ここでのレベルは「ベース素材/ブロック/mobが
 * その版に存在する」前提の値であり、存在しない場合は
 * {@link ContentResult#FALLBACK_BASE} / {@link ContentResult#MOB_FALLBACK}
 * へさらに劣化する（docs/CONTENT.md）。
 *
 * <p>時代区分の根拠（バニラの仕様）:
 * <ul>
 *   <li>give: 全版に存在。数値IDのみ〜1.6.4、名前ID＋NBT引数は1.7.2〜、
 *       表示名は平文NBT（〜1.12.2）→JSONテキスト（1.13〜）</li>
 *   <li>アイテムモデルoverride: 1.9〜（damage predicate）、
 *       CustomModelData: 1.14〜、item_model部品: 1.21.4〜</li>
 *   <li>setblock / summon: 1.7.2〜。防具立て: 1.8〜。
 *       item_display: 1.19.4〜</li>
 *   <li>スポーンエッグ: 1.1〜、ターゲットセレクタ（@p等）: 1.4.2〜</li>
 *   <li>リソースパック: 1.6.1〜（それ以前はテクスチャパック時代で
 *       サーバー配布の仕組み自体が無い）</li>
 * </ul>
 */
public record ContentSupport(
        String version,
        ContentResult item,
        ContentResult block,
        ContentResult mob,
        int packFormat) {

    /** 対応する全バージョン名（104件、エイリアス版含む）。 */
    public static final List<String> SUPPORTED_VERSIONS = List.of(
            "1.0.0", "1.1", "1.2.1", "1.2.2", "1.2.3", "1.2.4",
            "1.2.5", "1.3.1", "1.3.2", "1.4.2", "1.4.4", "1.4.5",
            "1.4.6", "1.4.7", "1.5", "1.5.1", "1.5.2", "1.6.1",
            "1.6.2", "1.6.4",
            "1.7.2", "1.7.3", "1.7.4", "1.7.5", "1.7.6", "1.7.7",
            "1.7.8", "1.7.9", "1.7.10",
            "1.8", "1.8.1", "1.8.2", "1.8.3", "1.8.4", "1.8.5",
            "1.8.6", "1.8.7", "1.8.8", "1.8.9",
            "1.9", "1.9.1", "1.9.2", "1.9.3", "1.9.4",
            "1.10", "1.10.1", "1.10.2", "1.11", "1.11.1", "1.11.2",
            "1.12", "1.12.1", "1.12.2",
            "1.13", "1.13.1", "1.13.2",
            "1.14", "1.14.1", "1.14.2", "1.14.3", "1.14.4",
            "1.15", "1.15.1", "1.15.2",
            "1.16", "1.16.1", "1.16.2", "1.16.3", "1.16.4", "1.16.5",
            "1.17", "1.17.1", "1.18", "1.18.1", "1.18.2",
            "1.19", "1.19.1", "1.19.2", "1.19.3", "1.19.4",
            "1.20", "1.20.1", "1.20.2", "1.20.3", "1.20.4", "1.20.5",
            "1.20.6",
            "1.21", "1.21.1", "1.21.2", "1.21.3", "1.21.4", "1.21.5",
            "1.21.6", "1.21.7", "1.21.8", "1.21.9", "1.21.10",
            "1.21.11",
            "26.1", "26.1.1", "26.1.2", "26.2", "26.3");

    /** リソースパックが存在する版か（1.6.1以降）。 */
    public boolean resourcePackSupported() {
        return packFormat > 0;
    }

    /**
     * 指定バージョンの対応レベル。アイテムは耐久のあるベース素材を
     * 前提とする（耐久の無い素材は1.9〜1.13.2で NAME_ONLY になる。
     * {@link #itemLevel(String, boolean)} 参照）。
     */
    public static ContentSupport forVersion(String version) {
        return new ContentSupport(version,
                itemLevel(version, true),
                blockLevel(version),
                mobLevel(version),
                packFormatFor(version));
    }

    /** アイテムの再現度。damageableBase はベース素材に耐久があるか。 */
    public static ContentResult itemLevel(String version, boolean damageableBase) {
        if (atLeast(version, "1.14")) {
            return ContentResult.FULL;
        }
        if (atLeast(version, "1.9")) {
            return damageableBase
                    ? ContentResult.DAMAGE_MODEL : ContentResult.NAME_ONLY;
        }
        if (atLeast(version, "1.7.2")) {
            return ContentResult.NAME_ONLY;
        }
        return ContentResult.BASE_ONLY;
    }

    /** ブロックの再現度。 */
    public static ContentResult blockLevel(String version) {
        if (atLeast(version, "1.14")) {
            return ContentResult.BLOCK_WITH_OVERLAY;
        }
        if (atLeast(version, "1.8")) {
            return ContentResult.BLOCK_NAMEPLATE;
        }
        if (atLeast(version, "1.7.2")) {
            return ContentResult.BASE_BLOCK_ONLY;
        }
        return ContentResult.UNSUPPORTED;
    }

    /** mobの再現度。 */
    public static ContentResult mobLevel(String version) {
        if (atLeast(version, "1.7.2")) {
            return ContentResult.FULL;
        }
        if (atLeast(version, "1.4.2")) {
            return ContentResult.SPAWN_EGG_ONLY;
        }
        return ContentResult.UNSUPPORTED;
    }

    /**
     * リソースパックの pack_format。1.6.1未満はパック自体が
     * 存在しないため -1 を返す。
     */
    public static int packFormatFor(String version) {
        // 新しい順に判定する。26.x は 1.21 より新しい扱い。
        String[][] table = {
            {"26.3", "97"}, {"26.2", "88"}, {"26.1", "84"}, {"1.21.11", "75"},
            {"1.21.9", "69"}, {"1.21.7", "64"}, {"1.21.6", "63"},
            {"1.21.5", "55"}, {"1.21.4", "46"}, {"1.21.2", "42"},
            {"1.21", "34"}, {"1.20.5", "32"}, {"1.20.3", "22"},
            {"1.20.2", "18"}, {"1.20", "15"}, {"1.19.4", "13"},
            {"1.19.3", "12"}, {"1.19", "9"}, {"1.18", "8"},
            {"1.17", "7"}, {"1.16.2", "6"}, {"1.15", "5"},
            {"1.13", "4"}, {"1.11", "3"}, {"1.9", "2"}, {"1.6.1", "1"},
        };
        for (String[] row : table) {
            if (atLeast(version, row[0])) {
                return Integer.parseInt(row[1]);
            }
        }
        return -1;
    }

    /** version が指定以上か（26.x 世代は 1.x 世代より新しい扱い）。 */
    public static boolean atLeast(String version, String minimum) {
        return compare(version, minimum) >= 0;
    }

    /** バージョン比較。26.x 世代は 1.x 世代より新しい。 */
    public static int compare(String a, String b) {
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
        String[] parts = (version == null ? "1.20.4" : version).trim().split("\\.");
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
}

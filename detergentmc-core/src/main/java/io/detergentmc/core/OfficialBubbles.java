package io.detergentmc.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * 公式バブルの同梱展開。fat jar 内の {@code /official-bubbles/*.jar} を
 * 初回起動時に {@code bubbles/} へ展開する。
 *
 * <ul>
 *   <li>既にあるファイルは上書きしない（ユーザーの差し替えを尊重）。</li>
 *   <li>展開済みは {@code bubbles/.official-bubbles.properties} に記録し、
 *       ユーザーが削除したバブルを再起動で復活させない。</li>
 * </ul>
 */
public final class OfficialBubbles {

    private static final Logger LOG = Logger.getLogger(OfficialBubbles.class.getName());

    /** 同梱する公式バブルの jar ファイル名（バージョン付き）。 */
    public static final List<String> BUNDLED_JARS = List.of(
            "awa-fortune-1.0.0.jar",
            "awa-memo-1.0.0.jar",
            "awa-mail-1.0.0.jar",
            "awa-seen-1.0.0.jar",
            "awa-dice-1.0.0.jar",
            "awa-essentials-1.0.0.jar",
            "awa-content-1.0.0.jar");

    static final String MARKER_FILE = ".official-bubbles.properties";

    private OfficialBubbles() {
    }

    /**
     * 不足している公式バブルを展開する。戻り値は今回展開した数。
     * リソースが無い環境（テスト等）では何もせず0を返す。
     */
    public static int extractBundledBubbles(Path bubblesDir) throws IOException {
        Files.createDirectories(bubblesDir);
        Path markerFile = bubblesDir.resolve(MARKER_FILE);
        Properties marker = new Properties();
        if (Files.exists(markerFile)) {
            try (InputStream in = Files.newInputStream(markerFile)) {
                marker.load(in);
            }
        }
        int extracted = 0;
        boolean markerChanged = false;
        for (String jarName : BUNDLED_JARS) {
            if (marker.containsKey(jarName)) {
                continue; // 展開済み（削除されていても復活させない）
            }
            Path target = bubblesDir.resolve(jarName);
            if (!Files.exists(target)) {
                try (InputStream in = OfficialBubbles.class
                        .getResourceAsStream("/official-bubbles/" + jarName)) {
                    if (in == null) {
                        continue; // 同梱されていないビルドでは静かにスキップ
                    }
                    Files.copy(in, target);
                    extracted++;
                    LOG.info("公式バブルを展開しました: " + jarName);
                }
            }
            marker.setProperty(jarName, "extracted");
            markerChanged = true;
        }
        if (markerChanged) {
            try (OutputStream out = Files.newOutputStream(markerFile)) {
                marker.store(out, "DetergentMC official bubbles already extracted."
                        + " Delete a line to re-extract that bubble on next start.");
            }
        }
        return extracted;
    }
}

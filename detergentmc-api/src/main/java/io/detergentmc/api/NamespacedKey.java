package io.detergentmc.api;

import java.util.Locale;

/**
 * 型安全なキー（SpongeのKey、PaperのNamespacedKeyに相当）。
 * バブルIDを名前空間にして衝突を避ける使い方を想定する。
 * 例: {@code NamespacedKey.of("awa-memo", "remind-interval")}
 */
public record NamespacedKey(String namespace, String key) {

    public NamespacedKey {
        namespace = normalize(namespace, "namespace");
        key = normalize(key, "key");
    }

    private static String normalize(String value, String what) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(what + " is required");
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z0-9._/-]+")) {
            throw new IllegalArgumentException("invalid " + what + ": " + value);
        }
        return normalized;
    }

    public static NamespacedKey of(String namespace, String key) {
        return new NamespacedKey(namespace, key);
    }

    /** {@code namespace:key} 形式から作る。コロンが無ければ minecraft 名前空間。 */
    public static NamespacedKey parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("key text is required");
        }
        int colon = text.indexOf(':');
        if (colon < 0) {
            return new NamespacedKey("minecraft", text);
        }
        return new NamespacedKey(text.substring(0, colon), text.substring(colon + 1));
    }

    @Override
    public String toString() {
        return namespace + ":" + key;
    }
}

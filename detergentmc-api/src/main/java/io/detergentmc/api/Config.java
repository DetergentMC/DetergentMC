package io.detergentmc.api;

import java.util.List;

/**
 * A simple hierarchical configuration, backed by a YAML file.
 * Keys use dot notation, e.g. {@code "language.default"}.
 */
public interface Config {

    String getString(String key, String defaultValue);

    int getInt(String key, int defaultValue);

    boolean getBoolean(String key, boolean defaultValue);

    List<String> getStringList(String key);

    boolean has(String key);

    /**
     * 値を設定する（ドット記法のキー）。ファイルへの保存は {@link #save()}。
     * 書き込み非対応の実装では UnsupportedOperationException。
     */
    default void set(String key, Object value) {
        throw new UnsupportedOperationException("this Config is read-only");
    }

    /** 現在の値をファイルへ保存する。ファイルを持たない実装では例外。 */
    default void save() {
        throw new UnsupportedOperationException("this Config has no file to save to");
    }

    /** ファイルから読み直す。ファイルを持たない実装では例外。 */
    default void reload() {
        throw new UnsupportedOperationException("this Config has no file to reload from");
    }
}

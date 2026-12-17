package io.detergentmc.api;

import io.detergentmc.api.content.ContentRegistry;
import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * What a Bubble gets when it is enabled: everything it needs to talk to
 * the server, without touching version-specific internals.
 */
public interface BubbleContext {

    /** The metadata from this Bubble's {@code bubble.yml}. */
    BubbleInfo info();

    /** A logger named after this Bubble. */
    Logger logger();

    /** This Bubble's own configuration (its {@code config.yml}). */
    Config config();

    /** Multilingual messages: translate keys for any supported locale. */
    Translator translator();

    /** The server event bus. */
    EventBus events();

    /** Register commands provided by this Bubble. */
    CommandRegistry commands();

    /** The running server (version-independent view). */
    Server server();

    /** Writable folder for this Bubble's data, e.g. {@code bubbles/<id>/}. */
    Path dataFolder();

    /**
     * このバブル専用のスケジューラ。バブル無効化時にタスクは自動で
     * キャンセルされる。
     */
    default Scheduler scheduler() {
        throw new UnsupportedOperationException("scheduler is not available in this context");
    }

    /**
     * カスタムコンテンツ（新しいアイテム/ブロック/mob）の登録と操作。
     * 仕組みと限界は docs/CONTENT.md 参照。
     */
    default ContentRegistry content() {
        throw new UnsupportedOperationException("content is not available in this context");
    }

    /** バブル間連携のためのサービスレジストリ。 */
    default ServiceRegistry services() {
        throw new UnsupportedOperationException("services are not available in this context");
    }
}

package io.detergentmc.core;

import io.detergentmc.api.ServiceRegistry;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 全バブル共有のサービスレジストリ。登録元バブルIDを記録し、
 * バブル無効化時にそのバブルの登録をまとめて解除する。
 */
public final class SimpleServiceRegistry {

    private record Entry(String ownerBubbleId, Object service) {
    }

    private final Map<Class<?>, Entry> services = new ConcurrentHashMap<>();

    /** バブル1つ分のビューを作る。 */
    public ServiceRegistry forBubble(String bubbleId) {
        return new ServiceRegistry() {
            @Override
            public <T> void register(Class<T> type, T service) {
                if (type == null || service == null) {
                    throw new IllegalArgumentException("type and service are required");
                }
                services.put(type, new Entry(bubbleId, service));
            }

            @Override
            public <T> Optional<T> get(Class<T> type) {
                Entry entry = services.get(type);
                return entry == null ? Optional.empty() : Optional.of(type.cast(entry.service()));
            }

            @Override
            public <T> void unregister(Class<T> type) {
                services.computeIfPresent(type,
                        (key, entry) -> entry.ownerBubbleId().equals(bubbleId) ? null : entry);
            }
        };
    }

    /** 指定バブルの登録を全て解除する（無効化時に呼ばれる）。 */
    public void unregisterAll(String bubbleId) {
        services.values().removeIf(entry -> entry.ownerBubbleId().equals(bubbleId));
    }
}

package io.detergentmc.api;

import java.util.Optional;

/**
 * バブル間連携のためのサービスレジストリ（SpongeのServiceManager風）。
 * 提供側バブルがインターフェース実装を登録し、利用側が型で引く。
 * 登録はバブル無効化時に自動で解除される。
 *
 * <pre>{@code
 * // 提供側
 * context.services().register(Economy.class, new MyEconomy());
 * // 利用側
 * context.services().get(Economy.class).ifPresent(e -> e.deposit(player, 100));
 * }</pre>
 */
public interface ServiceRegistry {

    /** サービスを登録する。同じ型の既存登録は置き換える。 */
    <T> void register(Class<T> type, T service);

    /** 登録済みサービスを引く。無ければ空。 */
    <T> Optional<T> get(Class<T> type);

    /** 自バブルの登録を解除する。 */
    <T> void unregister(Class<T> type);
}

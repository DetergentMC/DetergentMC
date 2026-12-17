package io.detergentmc.api;

import java.util.List;
import java.util.Locale;

/**
 * アイテムの束（素材＋個数＋表示名/lore）。不変。
 * 表示名/lore の反映はコマンド構文の版差をブリッジが吸収する:
 * 1.13〜1.20.4 はNBT、1.20.5以降はデータコンポーネント。
 * 1.13未満の内部サーバーでは表示名/lore付き give は
 * UnsupportedOperationException（素の give は可能）。
 */
public record ItemStack(String materialId, int amount, String displayName, List<String> lore) {

    public ItemStack {
        if (materialId == null || materialId.isBlank()) {
            throw new IllegalArgumentException("materialId is required");
        }
        materialId = materialId.trim().toLowerCase(Locale.ROOT);
        if (!materialId.contains(":")) {
            materialId = "minecraft:" + materialId;
        }
        if (amount < 1 || amount > 6400) {
            throw new IllegalArgumentException("amount must be 1..6400: " + amount);
        }
        lore = lore == null ? List.of() : List.copyOf(lore);
    }

    public static ItemStack of(Material material, int amount) {
        return new ItemStack(material.minecraftId(), amount, null, List.of());
    }

    public static ItemStack of(Material material) {
        return of(material, 1);
    }

    /** 列挙に無い素材をID文字列で指定する（例: "minecraft:stone" / "stone"）。 */
    public static ItemStack ofId(String materialId, int amount) {
        return new ItemStack(materialId, amount, null, List.of());
    }

    public ItemStack withAmount(int newAmount) {
        return new ItemStack(materialId, newAmount, displayName, lore);
    }

    public ItemStack withDisplayName(String name) {
        return new ItemStack(materialId, amount, name, lore);
    }

    public ItemStack withLore(List<String> newLore) {
        return new ItemStack(materialId, amount, displayName, newLore);
    }

    public boolean hasMeta() {
        return displayName != null || !lore.isEmpty();
    }
}

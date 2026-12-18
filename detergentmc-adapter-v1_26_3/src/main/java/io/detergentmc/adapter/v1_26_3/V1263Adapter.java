package io.detergentmc.adapter.v1_26_3;

import io.detergentmc.api.BlockType;
import io.detergentmc.api.VersionAdapter;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/**
 * Version adapter for Minecraft 26.3 (protocol 777).
 *
 * <p>Mapping tables only, same as the 26.2 adapter. Protocol 777 was
 * confirmed from the real vanilla 26.3 jar's version.json
 * (protocol_version: 777, world/data version 5023, resource pack
 * format 97.1, Java 25). The vanilla 26.3 server jar (SHA-1
 * {@code 33680f5f2ac32864d6d7cf5e56a705fdb3e05f4c}, verified against
 * the official piston-meta manifest) is downloaded at runtime and
 * never committed.
 *
 * <p>Which blocks exist in 26.3: every {@link BlockType} whose
 * {@code since} version is 26.3 or older. Blocks added in 26.3 are
 * not in the unified {@link BlockType} enum yet, so every unified
 * block known today is present here; a future unified block
 * introduced after 26.3 is automatically reported as unsupported
 * instead of silently mapping to a wrong id.
 *
 * <p>26.3 is the only version on protocol 777 (piston-meta lists no
 * hotfix releases for 26.3), so this module has a single adapter
 * class, like 26.2.
 */
public final class V1263Adapter implements VersionAdapter {

    public static final String MINECRAFT_VERSION = "26.3";
    public static final int PROTOCOL_VERSION = 777;

    private static final Map<BlockType, String> BLOCKS = new EnumMap<>(BlockType.class);

    static {
        for (BlockType block : BlockType.values()) {
            if (availableIn263(block)) {
                BLOCKS.put(block, block.minecraftId());
            }
        }
    }

    /**
     * Whether this unified block exists in Minecraft 26.3, decided
     * from the version that introduced it ({@link BlockType#since()}).
     */
    static boolean availableIn263(BlockType block) {
        return compareVersions(block.since(), MINECRAFT_VERSION) <= 0;
    }

    /**
     * Compares two dotted version strings numerically, segment by
     * segment ({@code "1.20" < "1.20.1" < "1.21" < "26.1" < "26.3"}).
     * Missing segments count as zero, so {@code "1.20"} equals
     * {@code "1.20.0"}.
     */
    static int compareVersions(String left, String right) {
        String[] a = left.split("\\.");
        String[] b = right.split("\\.");
        int length = Math.max(a.length, b.length);
        for (int i = 0; i < length; i++) {
            int x = i < a.length ? Integer.parseInt(a[i]) : 0;
            int y = i < b.length ? Integer.parseInt(b[i]) : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    @Override
    public String minecraftVersion() {
        return MINECRAFT_VERSION;
    }

    @Override
    public int protocolVersion() {
        return PROTOCOL_VERSION;
    }

    @Override
    public Optional<String> toMinecraftId(BlockType block) {
        return Optional.ofNullable(BLOCKS.get(block));
    }
}

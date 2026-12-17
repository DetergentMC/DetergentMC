package io.detergentmc.api;

/** ブロック単位の整数座標。 */
public record BlockPos(int x, int y, int z) {

    public BlockPos offset(int dx, int dy, int dz) {
        return new BlockPos(x + dx, y + dy, z + dz);
    }

    public BlockPos up() {
        return offset(0, 1, 0);
    }

    public BlockPos down() {
        return offset(0, -1, 0);
    }

    public Vector toVector() {
        return new Vector(x, y, z);
    }
}

package io.detergentmc.api;

/** 不変の3次元ベクトル。座標・速度・方向の共通表現。 */
public record Vector(double x, double y, double z) {

    public static final Vector ZERO = new Vector(0, 0, 0);

    public Vector add(Vector other) {
        return new Vector(x + other.x, y + other.y, z + other.z);
    }

    public Vector subtract(Vector other) {
        return new Vector(x - other.x, y - other.y, z - other.z);
    }

    public Vector multiply(double scale) {
        return new Vector(x * scale, y * scale, z * scale);
    }

    public double length() {
        return Math.sqrt(x * x + y * y + z * z);
    }

    public double distance(Vector other) {
        return subtract(other).length();
    }

    /** このベクトルをブロック座標に切り下げる。 */
    public BlockPos toBlockPos() {
        return new BlockPos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
    }
}

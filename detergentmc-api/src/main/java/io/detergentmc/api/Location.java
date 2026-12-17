package io.detergentmc.api;

/**
 * ワールド名＋座標＋向き。ワールド名は {@code minecraft:overworld} の
 * ようなディメンションID（{@link World#name()} と同じ形式）。
 * 向きが不要な場合は yaw/pitch = 0 でよい。
 */
public record Location(String world, double x, double y, double z, float yaw, float pitch) {

    public static final String OVERWORLD = "minecraft:overworld";
    public static final String NETHER = "minecraft:the_nether";
    public static final String END = "minecraft:the_end";

    public Location {
        if (world == null || world.isBlank()) {
            world = OVERWORLD;
        }
    }

    public Location(String world, double x, double y, double z) {
        this(world, x, y, z, 0f, 0f);
    }

    public static Location overworld(double x, double y, double z) {
        return new Location(OVERWORLD, x, y, z);
    }

    public Vector vector() {
        return new Vector(x, y, z);
    }

    public BlockPos blockPos() {
        return vector().toBlockPos();
    }

    public Location withWorld(String newWorld) {
        return new Location(newWorld, x, y, z, yaw, pitch);
    }
}

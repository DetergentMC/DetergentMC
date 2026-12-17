package io.detergentmc.core.bridge;

import io.detergentmc.api.BlockPos;
import io.detergentmc.api.BlockType;
import io.detergentmc.api.EntityType;
import io.detergentmc.api.Location;
import io.detergentmc.api.Weather;
import io.detergentmc.api.World;

/** バニラコンソールコマンド経由の {@link World} 実装。 */
public final class VanillaWorld implements World {

    private final String name;
    private final VanillaCommandSink sink;
    private final VanillaCommands commands;

    public VanillaWorld(String name, VanillaCommandSink sink, VanillaCommands commands) {
        this.name = name;
        this.sink = sink;
        this.commands = commands;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public void setTime(long ticks) {
        sink.sendCommand(commands.setTime(name, ticks));
    }

    @Override
    public void setWeather(Weather weather, int durationSeconds) {
        sink.sendCommand(commands.setWeather(name, weather, durationSeconds));
    }

    @Override
    public void setBlock(BlockPos pos, BlockType type) {
        sink.sendCommand(commands.setBlock(name, pos, type));
    }

    @Override
    public void summon(EntityType type, Location location) {
        sink.sendCommand(commands.summon(type, location.withWorld(name)));
    }

    @Override
    public void killEntities(EntityType type) {
        sink.sendCommand(commands.killEntities(name, type));
    }
}

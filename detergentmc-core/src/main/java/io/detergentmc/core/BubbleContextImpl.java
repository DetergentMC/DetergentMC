package io.detergentmc.core;

import io.detergentmc.api.BubbleContext;
import io.detergentmc.api.BubbleInfo;
import io.detergentmc.api.CommandRegistry;
import io.detergentmc.api.Config;
import io.detergentmc.api.EventBus;
import io.detergentmc.api.Scheduler;
import io.detergentmc.api.ServiceRegistry;
import io.detergentmc.api.Server;
import io.detergentmc.api.Translator;
import io.detergentmc.api.content.ContentRegistry;
import java.nio.file.Path;
import java.util.logging.Logger;

/** The {@link BubbleContext} handed to one Bubble while it is enabled. */
public final class BubbleContextImpl implements BubbleContext {

    private final BubbleInfo info;
    private final Config config;
    private final Translator translator;
    private final EventBus events;
    private final CommandRegistry commands;
    private final Server server;
    private final Path dataFolder;
    private final BubbleScheduler scheduler;
    private final ServiceRegistry services;
    private final ContentRegistry content;

    public BubbleContextImpl(BubbleInfo info, Config config, Translator translator,
            EventBus events, CommandRegistry commands, Server server, Path dataFolder) {
        this(info, config, translator, events, commands, server, dataFolder, null, null);
    }

    public BubbleContextImpl(BubbleInfo info, Config config, Translator translator,
            EventBus events, CommandRegistry commands, Server server, Path dataFolder,
            ServiceRegistry services) {
        this(info, config, translator, events, commands, server, dataFolder, services, null);
    }

    public BubbleContextImpl(BubbleInfo info, Config config, Translator translator,
            EventBus events, CommandRegistry commands, Server server, Path dataFolder,
            ServiceRegistry services, ContentRegistry content) {
        this.info = info;
        this.config = config;
        this.translator = translator;
        this.events = events;
        this.commands = commands;
        this.server = server;
        this.dataFolder = dataFolder;
        this.scheduler = new BubbleScheduler(info.id());
        this.services = services;
        this.content = content;
    }

    @Override
    public BubbleInfo info() {
        return info;
    }

    @Override
    public Logger logger() {
        return Logger.getLogger("DetergentMC." + info.id());
    }

    @Override
    public Config config() {
        return config;
    }

    @Override
    public Translator translator() {
        return translator;
    }

    @Override
    public EventBus events() {
        return events;
    }

    @Override
    public CommandRegistry commands() {
        return commands;
    }

    @Override
    public Server server() {
        return server;
    }

    @Override
    public Path dataFolder() {
        return dataFolder;
    }

    @Override
    public Scheduler scheduler() {
        return scheduler;
    }

    @Override
    public ContentRegistry content() {
        if (content == null) {
            throw new UnsupportedOperationException("content is not available in this context");
        }
        return content;
    }

    @Override
    public ServiceRegistry services() {
        if (services == null) {
            throw new UnsupportedOperationException("services are not available in this context");
        }
        return services;
    }

    /** バブル無効化時にスケジューラを止める（BubbleLoader が呼ぶ）。 */
    public void closeScheduler() {
        scheduler.close();
    }
}

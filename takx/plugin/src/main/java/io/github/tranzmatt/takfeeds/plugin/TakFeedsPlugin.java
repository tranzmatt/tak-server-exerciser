package io.github.tranzmatt.takfeeds.plugin;

import gov.tak.api.comms.commo.ICommonCommoManager;
import gov.tak.api.comms.takserver.ITakServerConnectionManager;
import gov.tak.api.cot.ICotEventReceiver;
import gov.tak.api.location.ILocationProviderManager;
import gov.takx.api.plugin.annotations.AppPlugin;
import gov.takx.api.plugin.annotations.PluginDescriptor;
import gov.takx.api.plugin.annotations.PluginSpecification;
import gov.takx.api.plugin.app.AAppPlugin;
import gov.takx.api.plugin.app.IAppPluginManager.AutoStartMode;
import gov.takx.api.plugin.support.SupportedPlatformVersion;
import gov.takx.api.globe.IGlobeManager;
import gov.takx.api.ui.ComponentPosition;
import gov.takx.api.ui.IUISpaceManager;
import gov.takx.platform.ui.ComponentDescriptorBuilder;
import jakarta.inject.Inject;
import io.github.tranzmatt.takfeeds.core.ControllerOptions;
import io.github.tranzmatt.takfeeds.core.Feed;
import io.github.tranzmatt.takfeeds.core.FeedController;
import io.github.tranzmatt.takfeeds.core.FeedOptions;
import io.github.tranzmatt.takfeeds.core.Feeds;
import io.github.tranzmatt.takfeeds.core.HttpSource;
import io.github.tranzmatt.takfeeds.core.JdkHttpSource;
import io.github.tranzmatt.takfeeds.core.PositionResolver;
import io.github.tranzmatt.takfeeds.core.Settings;
import java.net.URL;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** TAKX app plugin entry point: puts live public data on the map and/or sends it to the TAK Server. */
@AppPlugin(
        autoStartMode = AutoStartMode.start,
        spec = @PluginSpecification(
                family = "io.github.tranzmatt.takfeeds",
                type = "tak-feeds App Plugin",
                version = "0.1.0",
                iconPath = "icons/tak-feeds.png",
                minimumSupportedVersion = SupportedPlatformVersion.V3_4),
        descriptor = @PluginDescriptor(
                name = "tak-feeds",
                description = "Live public data for the map and TAK Server",
                longDescription = "Polls aircraft, natural events and more around your location or a spot you pick, "
                        + "and shows them on your map and/or sends them to the TAK Server."))
public class TakFeedsPlugin extends AAppPlugin {
    private static final Logger LOG = LoggerFactory.getLogger(TakFeedsPlugin.class);
    private static final URL ICON_URL = TakFeedsPlugin.class.getClassLoader().getResource("icons/tak-feeds.png");

    private final ICommonCommoManager commo;
    private final IUISpaceManager ui;
    private final ICotEventReceiver receiver;
    private final ILocationProviderManager location;
    private final IGlobeManager globes;
    private final ITakServerConnectionManager servers;
    private FeedsPanel panel;
    private FeedController controller;
    private PositionResolver position;
    private LocalMapSink localSink;
    private ServerSink serverSink;
    private ScheduledExecutorService scheduler;

    @Inject
    public TakFeedsPlugin(ICommonCommoManager commo, IUISpaceManager ui, ICotEventReceiver receiver,
            ILocationProviderManager location, IGlobeManager globes, ITakServerConnectionManager servers) {
        this.commo = commo;
        this.ui = ui;
        this.receiver = receiver;
        this.location = location;
        this.globes = globes;
        this.servers = servers;
    }

    @Override
    public void start() {
        panel = new FeedsPanel();
        ui.addComponent(new ComponentDescriptorBuilder(panel, "tak-feeds")
                .setTooltipText("tak-feeds: live public data")
                .setIcon(ICON_URL)
                .setComponentPosition(ComponentPosition.RIGHT)
                .build(), panel);

        Settings settings = new Settings();
        position = new PositionResolver(settings, new ClientLocationSource(location), msg -> LOG.info("tak-feeds: {}", msg));
        localSink = new LocalMapSink(receiver);
        serverSink = new ServerSink(commo, servers);
        HttpSource http = new JdkHttpSource(Duration.ofSeconds(20), Feeds.USER_AGENT);
        List<Feed> feeds = new ArrayList<>();
        for (String name : Feeds.names()) {
            if (settings.enabledFeeds().contains(name)) {
                feeds.add(Feeds.create(name, http, FeedOptions.defaultsFor(name)));
            }
        }
        controller = new FeedController(feeds, position, Map.of(),
                new ControllerOptions(settings.sendRate(), ControllerOptions.defaults().maxQueue()), Clock.systemUTC());
        controller.addSink(localSink);
        controller.addSink(serverSink);
        controller.setSinkEnabled("local", settings.localOutput());
        controller.setSinkEnabled("server", settings.serverOutput());

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tak-feeds-plugin");
            t.setDaemon(true);
            return t;
        });
        FeedController toStart = controller;
        // give TAKX a moment to finish starting (location provider, server connection) before polling
        scheduler.schedule(() -> {
            try {
                toStart.start();
            } catch (RuntimeException e) {
                LOG.error("tak-feeds: could not start feeds", e);
            }
        }, 2, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::logStatus, 60, 60, TimeUnit.SECONDS);
        LOG.info("tak-feeds started");
    }

    private void logStatus() {
        try {
            LOG.info("tak-feeds: local={} (refused {}) server={} position={} feeds={}", localSink.sent(), localSink.failed(),
                    serverSink.sent(), position.describe(), controller.status());
        } catch (RuntimeException e) {
            LOG.warn("tak-feeds: status line failed", e);
        }
    }

    @Override
    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (controller != null) {
            controller.stop();
            controller = null;
        }
        if (panel != null) {
            ui.removeComponent(panel);
            panel = null;
        }
        LOG.info("tak-feeds stopped");
    }

    @Override
    public void shutdown() {
        // nothing beyond stop()
    }
}

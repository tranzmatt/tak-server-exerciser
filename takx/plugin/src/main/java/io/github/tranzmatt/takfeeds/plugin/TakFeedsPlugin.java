package io.github.tranzmatt.takfeeds.plugin;

import gov.tak.api.comms.commo.ICommonCommoManager;
import gov.tak.api.comms.commo.ICotEventListener;
import gov.tak.api.comms.takserver.ITakServerConnectionManager;
import gov.tak.api.cot.ICotEventReceiver;
import gov.tak.api.cot.importer.ImportResult;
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
import io.github.tranzmatt.takfeeds.core.AisFeed;
import io.github.tranzmatt.takfeeds.core.Area;
import io.github.tranzmatt.takfeeds.core.AreaBook;
import io.github.tranzmatt.takfeeds.core.ControllerOptions;
import io.github.tranzmatt.takfeeds.core.Feed;
import io.github.tranzmatt.takfeeds.core.FeedController;
import io.github.tranzmatt.takfeeds.core.FeedOptions;
import io.github.tranzmatt.takfeeds.core.Follow;
import io.github.tranzmatt.takfeeds.core.GpsdFollower;
import io.github.tranzmatt.takfeeds.core.Feeds;
import io.github.tranzmatt.takfeeds.core.HttpSource;
import io.github.tranzmatt.takfeeds.core.JdkHttpSource;
import io.github.tranzmatt.takfeeds.core.KeyResolver;
import io.github.tranzmatt.takfeeds.core.KeyVault;
import io.github.tranzmatt.takfeeds.core.SettingsAutoSaver;
import io.github.tranzmatt.takfeeds.core.PositionMode;
import io.github.tranzmatt.takfeeds.core.PositionResolver;
import io.github.tranzmatt.takfeeds.core.Settings;
import java.net.URL;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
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
    private final Settings settings = new Settings();
    /** The plugin's own copy of the settings, in this user's home: it survives TAKX being killed instead of closed. */
    private final SettingsAutoSaver saver = new SettingsAutoSaver(settings,
            java.nio.file.Path.of(System.getProperty("user.home"), ".tak-feeds", "settings.json"));
    private final KeyResolver keys = new KeyResolver(settings, System::getenv);
    /** Typed keys the user chose to remember: this operating-system user's own folder, never a shared one. */
    private final KeyVault vault = new KeyVault(java.nio.file.Path.of(System.getProperty("user.home"), ".tak-feeds", "custom-keys"));
    private FeedsPanel panel;
    private FeedController controller;
    private PositionResolver position;
    private GpsdFollower gpsd;
    private LocalMapSink localSink;
    private ServerSink serverSink;
    private MapPicker picker;
    private MapFollower follower;
    private PinOverlay overlay;
    private volatile AreaHoverBox hover;
    /** Hears events arriving from the network, so areas another client drew can be explained too. */
    private ICotEventListener received;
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
        if (saver.loadInto()) {
            LOG.info("tak-feeds: settings loaded from the saved file");
        }
        gpsd = new GpsdFollower(settings, Clock.systemUTC());
        Follow follow = new Follow(Clock.systemUTC());
        position = new PositionResolver(settings, new ClientLocationSource(location), gpsd, msg -> LOG.info("tak-feeds: {}", msg), follow);
        AreaBook areas = new AreaBook(Clock.systemUTC());
        localSink = new LocalMapSink(receiver, areas);
        serverSink = new ServerSink(commo, servers);
        HttpSource http = new JdkHttpSource(Duration.ofSeconds(20), Feeds.USER_AGENT);
        List<Feed> feeds = new ArrayList<>();
        for (String name : Feeds.names()) {
            Feed feed = Feeds.create(name, http, FeedOptions.defaultsFor(name), keys);
            if (feed instanceof AisFeed ais) {
                ais.onMove(() -> LOG.info("tak-feeds: AIS area moved, resubscribed"));
            }
            feeds.add(feed);
        }
        controller = new FeedController(feeds, position, Map.of(),
                new ControllerOptions(settings.sendRate(), ControllerOptions.defaults().maxQueue()), Clock.systemUTC());
        controller.addSink(localSink);
        controller.addSink(serverSink);
        controller.setSinkEnabled("local", settings.localOutput());
        controller.setSinkEnabled("server", settings.serverOutput());
        for (String name : Feeds.names()) {
            controller.setFeedEnabled(name, settings.enabledFeeds().contains(name));
        }

        loadRememberedKeys();
        FeedController built = controller;
        PositionResolver resolver = position;
        picker = new MapPicker(globes);
        follower = new MapFollower(globes, follow);
        overlay = new PinOverlay(localSink);
        AreaHoverBox hoverBox = new AreaHoverBox(globes, areas, Clock.systemUTC());
        hover = hoverBox;
        received = event -> {
            if ("u-d-f".equals(event.getType())) {
                areas.note(event.toString());
            }
            return CompletableFuture.completedFuture(ImportResult.IGNORE); // only listening; TAKX discards this
        };
        commo.addCotEventListener(received);
        panel = new FeedsPanel(settings, built, resolver, keys,
                new FeedsPanel.Hooks(this::pickOnMap, this::cancelPick, this::refreshOverlay, gpsd::statusText, gpsd::sync, this::keysChanged,
                        this::followItem, this::cancelFollow, this::stopFollowing));
        ui.addComponent(new ComponentDescriptorBuilder(panel, "tak-feeds")
                .setTooltipText("tak-feeds: live public data")
                .setIcon(ICON_URL)
                .setComponentPosition(ComponentPosition.RIGHT)
                .build(), panel);

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tak-feeds-plugin");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::logStatus, 60, 60, TimeUnit.SECONDS);
        // first save after TAKX has had time to hand its own copy back, then whenever something changed
        scheduler.scheduleWithFixedDelay(saver::saveIfChanged, 10, 3, TimeUnit.SECONDS);
        // the map may not exist yet, so keep trying; attaching twice does nothing
        scheduler.scheduleWithFixedDelay(() -> javax.swing.SwingUtilities.invokeLater(() -> {
            if (hover == hoverBox) { // not after the plugin has stopped
                hoverBox.attach();
            }
        }), 1, 3, TimeUnit.SECONDS);
        LOG.info("tak-feeds started");
    }

    /** Pick on map pressed (event thread): wait for one click on the globe, then pin that spot. */
    private void pickOnMap() {
        FeedsPanel shown = panel;
        MapPicker mapPicker = picker;
        if (shown == null || mapPicker == null) {
            return;
        }
        boolean armed = mapPicker.arm(fix -> {
            shown.setPicking(false);
            shown.setPin(fix.lat(), fix.lon());
        }, () -> javax.swing.SwingUtilities.invokeLater(() -> shown.setPicking(false))); // may run on the stop thread
        if (armed) {
            shown.setPicking(true);
        } else {
            LOG.warn("tak-feeds: there is no map to pick on yet");
        }
    }

    private void cancelPick() {
        MapPicker mapPicker = picker;
        if (mapPicker != null) {
            mapPicker.disarm();
        }
    }

    /** Follow item pressed (event thread): wait for a click on an item, then keep the map and the feeds on it. */
    private void followItem() {
        FeedsPanel shown = panel;
        MapFollower mapFollower = follower;
        if (shown == null || mapFollower == null) {
            return;
        }
        boolean armed = mapFollower.arm(() -> {
            shown.setFollowPicking(false);
            shown.setFollowing(true);
            followChanged();
        }, () -> shown.setFollowPicking(false));
        if (armed) {
            shown.setFollowPicking(true);
        } else {
            LOG.warn("tak-feeds: there is no map to pick on yet");
        }
    }

    private void cancelFollow() {
        MapFollower mapFollower = follower;
        if (mapFollower != null) {
            mapFollower.disarm();
        }
    }

    private void stopFollowing() {
        FeedsPanel shown = panel;
        MapFollower mapFollower = follower;
        if (shown == null || mapFollower == null) {
            return;
        }
        mapFollower.stop();
        shown.setFollowing(false);
        followChanged();
    }

    /** The place the feeds look at has jumped: poll there now, and update the pin circle. */
    private void followChanged() {
        ScheduledExecutorService worker = scheduler;
        FeedController running = controller;
        if (worker != null && running != null) {
            worker.execute(() -> {
                running.pollNow();
                refreshOverlay();
            });
        }
    }

    /** Keeps the pin and radius circle on this client's own map in step with the settings (never sent anywhere). */
    private void refreshOverlay() {
        PinOverlay o = overlay;
        if (o == null) {
            return;
        }
        boolean following = position != null && position.following();
        if (!following && settings.mode() == PositionMode.PINNED && settings.pin().isPresent()) {
            o.show(new Area("pinned", settings.pinLat(), settings.pinLon(), settings.radiusKm()));
        } else {
            o.clear();
        }
    }

    private void closeGpsd() {
        GpsdFollower g = gpsd;
        gpsd = null;
        if (g != null) {
            g.close();
        }
    }

    private void takeDownMapHelpers() {
        ICotEventListener listener = received;
        received = null;
        if (listener != null) {
            commo.removeCotEventListener(listener);
        }
        AreaHoverBox hoverBox = hover;
        hover = null;
        if (hoverBox != null) {
            javax.swing.SwingUtilities.invokeLater(hoverBox::detach); // Swing work, and this may be the stop thread
        }
        MapPicker mapPicker = picker;
        picker = null;
        if (mapPicker != null) {
            mapPicker.disarm();
        }
        MapFollower mapFollower = follower;
        follower = null;
        if (mapFollower != null) {
            javax.swing.SwingUtilities.invokeLater(() -> {
                mapFollower.disarm();
                mapFollower.stop();
            });
        }
        PinOverlay o = overlay;
        overlay = null;
        if (o != null) {
            o.clear();
        }
    }

    private void logStatus() {
        try {
            String gpsdText = gpsd.statusText();
            LOG.info("tak-feeds: local={} (refused {}) server={} position={}{} feeds={}", localSink.sent(), localSink.failed(),
                    serverSink.sent(), position.describe(), gpsdText.isEmpty() ? "" : " [" + gpsdText + "]", controller.status());
        } catch (RuntimeException e) {
            LOG.warn("tak-feeds: status line failed", e);
        }
    }

    @Override
    public void stop() {
        saver.saveIfChanged();
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (controller != null) {
            controller.stop();
            controller = null;
        }
        takeDownMapHelpers();
        closeGpsd();
        if (panel != null) {
            panel.dispose();
            ui.removeComponent(panel);
            panel = null;
        }
        LOG.info("tak-feeds stopped");
    }

    /** If the user asked to remember typed keys, brings them back from this user's own file. Values are never logged. */
    private void loadRememberedKeys() {
        if (!settings.rememberKeys()) {
            return;
        }
        int n = 0;
        for (var e : vault.load().entrySet()) {
            try {
                keys.setCustom(e.getKey(), e.getValue());
                n++;
            } catch (IllegalArgumentException ignored) {
                // a damaged line in the file; skip it
            }
        }
        LOG.info("tak-feeds: " + n + " remembered key(s) loaded");
    }

    /** A typed key or the remember choice changed: keep the file in step, or remove it if remembering is off. */
    private void keysChanged() {
        try {
            if (settings.rememberKeys()) {
                vault.save(keys.customValues());
            } else {
                vault.delete();
            }
        } catch (RuntimeException e) {
            LOG.warn("tak-feeds: could not update the remembered keys: " + io.github.tranzmatt.takfeeds.core.Secrets.redact(e.getMessage()));
        }
    }

    /** TAKX saves this with its own settings and hands it back through {@link #restore}. */
    @Override
    public String store() {
        saver.saveIfChanged();
        return settings.toJson();
    }

    @Override
    public void restore(String saved) {
        settings.apply(Settings.fromJson(saved));
        // the plugin's own file is at least as recent as TAKX's copy, so it wins when there is one
        boolean own = saver.loadInto();
        LOG.info("tak-feeds: settings restored" + (own ? " (from the saved file)" : ""));
        loadRememberedKeys();
        FeedsPanel shown = panel;
        if (shown != null) {
            javax.swing.SwingUtilities.invokeLater(shown::loadFromSettings);
        }
    }

    @Override
    public void shutdown() {
        takeDownMapHelpers();
        closeGpsd();
    }
}

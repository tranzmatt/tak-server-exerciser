package io.github.tranzmatt.takfeeds.plugin;

import com.atakmap.commoncommo.CoTSendMethod;
import gov.tak.api.comms.commo.ICommonCommoManager;
import gov.tak.api.comms.takserver.ITakServerConnection;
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
import java.net.URL;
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
        LOG.info("tak-feeds started");
        // Task 1 spike: prove each service injects and what it reports (removed once the real wiring exists)
        long connected = servers.getTakServerConnections().stream().filter(ITakServerConnection::isConnected).count();
        LOG.info("tak-feeds spike: receiver={} globes={} location={} servers={} connected={} sendMethod={} commo={}",
                receiver != null, globes.getGlobeCount(), location.getCurrentLocation(),
                servers.getTakServerConnections().size(), connected, CoTSendMethod.TAK_SERVER, commo != null);
    }

    @Override
    public void stop() {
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

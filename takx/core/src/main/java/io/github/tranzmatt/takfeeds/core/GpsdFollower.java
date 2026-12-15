package io.github.tranzmatt.takfeeds.core;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

/**
 * Keeps a {@link GpsdClient} running exactly when the settings choose gpsd, pointed at the chosen host and port.
 * Starts it on demand, restarts it when the host or port change, and stops it when another source is chosen.
 */
public final class GpsdFollower implements PositionSource, AutoCloseable {
    private static final Duration MAX_FIX_AGE = Duration.ofSeconds(60);

    private final Settings settings;
    private final Clock clock;
    private GpsdClient client;
    private String runningHost;
    private int runningPort;
    private boolean closed;

    public GpsdFollower(Settings settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    /** Makes the running client match the settings: start, restart on a new host or port, or stop. */
    public synchronized void sync() {
        boolean want = !closed && settings.mode() == PositionMode.GPSD;
        String host = settings.gpsdHost();
        int port = settings.gpsdPort();
        if (client != null && (!want || port != runningPort || !host.equals(runningHost))) {
            client.close();
            client = null;
        }
        if (want && client == null) {
            client = new GpsdClient(host, port, clock, MAX_FIX_AGE);
            runningHost = host;
            runningPort = port;
            client.start();
        }
    }

    @Override
    public synchronized Optional<Fix> current() {
        sync();
        return client == null ? Optional.empty() : client.current();
    }

    /** One line for the panel, such as {@code gpsd 192.0.2.10:2947: fix}; empty when gpsd is not the chosen source. */
    public synchronized String statusText() {
        sync();
        if (client == null) {
            return "";
        }
        String prefix = "gpsd " + runningHost + ":" + runningPort + ": ";
        return switch (client.status()) {
            case FIX -> prefix + "fix";
            case CONNECTED -> prefix + "connected, no fix";
            case DISCONNECTED -> client.lastError() == null ? prefix + "connecting" : prefix + "unreachable: " + client.lastError();
        };
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (client != null) {
            client.close();
            client = null;
        }
    }
}

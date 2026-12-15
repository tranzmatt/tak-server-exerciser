package io.github.tranzmatt.takfeeds.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * Follows a gpsd server: connects, asks for a JSON watch, and keeps the latest position report. Reconnects
 * with a growing pause (1 s, doubling to 30 s). A fix older than {@code maxAge} counts as no fix.
 *
 * <p>Behaves like the Python tool's {@code gpsd.py}: only TPV reports with a 2D or 3D fix are used.
 */
public final class GpsdClient implements PositionSource, AutoCloseable {
    /** What the panel shows: not connected, connected but no recent fix, or following a fix. */
    public enum Status { DISCONNECTED, CONNECTED, FIX }

    private static final System.Logger LOG = System.getLogger("tak-feeds");
    private static final int MAX_LINE_BYTES = 64 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final long MAX_BACKOFF_MS = 30_000;
    private static final byte[] WATCH = "?WATCH={\"enable\":true,\"json\":true};\n".getBytes(StandardCharsets.UTF_8);

    private final String host;
    private final int port;
    private final Clock clock;
    private final Duration maxAge;
    private final Object lock = new Object();
    private Thread thread;
    private volatile boolean closed;
    private volatile Socket socket;
    private volatile boolean connected;
    private volatile String lastError;
    private volatile Fix fix;
    private volatile Instant fixTime;

    public GpsdClient(String host, int port, Clock clock, Duration maxAge) {
        this.host = host;
        this.port = port;
        this.clock = clock;
        this.maxAge = maxAge;
    }

    /** Starts following in a background thread. Does nothing if already started or closed. */
    public void start() {
        synchronized (lock) {
            if (thread != null || closed) {
                return;
            }
            thread = new Thread(this::run, "tak-feeds-gpsd");
            thread.setDaemon(true);
            thread.start();
        }
    }

    /** Stops following and returns promptly, even in the middle of connecting or waiting to retry. */
    @Override
    public void close() {
        Thread t;
        synchronized (lock) {
            closed = true;
            t = thread;
        }
        closeQuietly(socket);
        if (t != null) {
            t.interrupt();
            try {
                t.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        connected = false;
    }

    @Override
    public Optional<Fix> current() {
        Fix f = fix;
        Instant at = fixTime;
        if (f == null || at == null || Duration.between(at, clock.instant()).compareTo(maxAge) > 0) {
            return Optional.empty();
        }
        return Optional.of(f);
    }

    public Status status() {
        if (!connected) {
            return Status.DISCONNECTED;
        }
        return current().isPresent() ? Status.FIX : Status.CONNECTED;
    }

    /** Why the last connection attempt failed or ended; null while connected and well. */
    public String lastError() {
        return lastError;
    }

    /** The position in a gpsd TPV report, or empty if the line is not a TPV with a usable 2D/3D fix. */
    public static Optional<Fix> parseTpv(String jsonLine) {
        if (jsonLine == null || jsonLine.isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> m;
        try {
            m = Feeds.asMap(Json.parse(jsonLine));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (m == null || !"TPV".equals(m.get("class"))) {
            return Optional.empty();
        }
        Double mode = Json.num(m.get("mode"));
        Double lat = Json.num(m.get("lat"));
        Double lon = Json.num(m.get("lon"));
        if (mode == null || mode < 2 || lat == null || lon == null) {
            return Optional.empty();
        }
        return Fix.fromReceiver(lat, lon);
    }

    private void run() {
        long backoff = 1000;
        while (!closed) {
            try (Socket s = new Socket()) {
                socket = s;
                s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
                s.setSoTimeout(READ_TIMEOUT_MS);
                s.getOutputStream().write(WATCH);
                s.getOutputStream().flush();
                connected = true;
                lastError = null;
                backoff = 1000;
                LOG.log(System.Logger.Level.INFO, "gpsd connected at {0}:{1}", host, port);
                readReports(s.getInputStream());
                lastError = "gpsd closed the connection";
            } catch (IOException e) {
                if (!closed) {
                    lastError = describe(e);
                    LOG.log(System.Logger.Level.WARNING, "gpsd unavailable ({0}); retrying in {1} s", lastError, backoff / 1000);
                }
            } finally {
                connected = false;
                socket = null;
            }
            if (closed) {
                return;
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                return;
            }
            backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
        }
    }

    private void readReports(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        boolean skipping = false;
        int b;
        while (!closed && (b = in.read()) >= 0) {
            if (b == '\n') {
                if (!skipping) {
                    accept(line.toString(StandardCharsets.UTF_8));
                }
                line.reset();
                skipping = false;
            } else if (!skipping) {
                if (line.size() >= MAX_LINE_BYTES) {
                    skipping = true; // an absurdly long line is not a report: drop it up to the next newline
                    line.reset();
                } else {
                    line.write(b);
                }
            }
        }
    }

    private void accept(String line) {
        Optional<Fix> parsed = parseTpv(line);
        if (parsed.isPresent()) {
            boolean first = fix == null;
            fix = parsed.get();
            fixTime = clock.instant();
            if (first) {
                LOG.log(System.Logger.Level.INFO, "gpsd first fix: {0}, {1}", fix.lat(), fix.lon());
            }
        }
    }

    private static String describe(IOException e) {
        String m = e.getMessage();
        return e.getClass().getSimpleName() + (m == null || m.isBlank() ? "" : ": " + m);
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // closing to unblock the reader; nothing to do if it fails
            }
        }
    }
}

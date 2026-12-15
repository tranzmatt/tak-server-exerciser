package io.github.tranzmatt.takfeeds.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The user's choices: what to show, where, how far. Mutable and thread-safe. Persisted as JSON by
 * {@link #toJson()} / {@link #fromJson(String)}, which never contain API keys or passwords.
 */
public final class Settings {
    public static final double MIN_RADIUS_KM = 1.0;
    public static final double MAX_RADIUS_KM = 2000.0;
    public static final double DEFAULT_RADIUS_KM = 150.0;
    public static final double MAX_SEND_RATE = 1000.0;
    public static final double DEFAULT_SEND_RATE = 50.0;
    public static final String DEFAULT_GPSD_HOST = "127.0.0.1";
    public static final int DEFAULT_GPSD_PORT = 2947;
    public static final String DEFAULT_KEYS_FILE = "~/.bashrc.keys";

    private boolean localOutput = true;
    private boolean serverOutput = true;
    private PositionMode mode = PositionMode.CLIENT;
    private Fix pin;
    private double radiusKm = DEFAULT_RADIUS_KM;
    /** Feeds that need no API key start ticked; keyed ones are an explicit opt-in because they use the user's quota. */
    private Set<String> enabledFeeds = defaultFeeds();
    private double sendRate = DEFAULT_SEND_RATE;
    private String gpsdHost = DEFAULT_GPSD_HOST;
    private int gpsdPort = DEFAULT_GPSD_PORT;
    private String keysFile = DEFAULT_KEYS_FILE;
    private boolean customKeysOnly;
    private boolean rememberKeys;

    public synchronized boolean localOutput() {
        return localOutput;
    }

    public synchronized void setLocalOutput(boolean v) {
        this.localOutput = v;
    }

    public synchronized boolean serverOutput() {
        return serverOutput;
    }

    public synchronized void setServerOutput(boolean v) {
        this.serverOutput = v;
    }

    public synchronized PositionMode mode() {
        return mode;
    }

    public synchronized void setMode(PositionMode m) {
        this.mode = java.util.Objects.requireNonNull(m);
    }

    public synchronized Double pinLat() {
        return pin == null ? null : pin.lat();
    }

    public synchronized Double pinLon() {
        return pin == null ? null : pin.lon();
    }

    public synchronized Optional<Fix> pin() {
        return Optional.ofNullable(pin);
    }

    /** Pins a spot. Throws {@link IllegalArgumentException}, changing nothing, if the coordinates are invalid. */
    public synchronized void setPin(double lat, double lon) {
        this.pin = new Fix(lat, lon);
    }

    public synchronized void clearPin() {
        this.pin = null;
    }

    public synchronized double radiusKm() {
        return radiusKm;
    }

    /** Sets the radius, clamped to 1..2000 km. NaN is rejected. */
    public synchronized void setRadiusKm(double km) {
        if (Double.isNaN(km)) {
            throw new IllegalArgumentException("radius is not a number");
        }
        this.radiusKm = clampRadius(km);
    }

    private static double clampRadius(double km) {
        return Math.max(MIN_RADIUS_KM, Math.min(MAX_RADIUS_KM, km));
    }

    /** The enabled feed names, in the order the feeds are listed. */
    private static Set<String> defaultFeeds() {
        Set<String> keyless = new LinkedHashSet<>();
        for (String name : Feeds.names()) {
            if (Feeds.requiredKey(name) == null) {
                keyless.add(name);
            }
        }
        return keyless;
    }

    public synchronized Set<String> enabledFeeds() {
        return Set.copyOf(enabledFeeds);
    }

    /** Sets the enabled feeds. Names this build does not know are ignored (a settings file may be from a newer one). */
    public synchronized void setEnabledFeeds(Collection<String> names) {
        Set<String> kept = new LinkedHashSet<>();
        for (String known : Feeds.names()) {
            if (names.contains(known)) {
                kept.add(known);
            }
        }
        this.enabledFeeds = kept;
    }

    public synchronized String gpsdHost() {
        return gpsdHost;
    }

    public synchronized int gpsdPort() {
        return gpsdPort;
    }

    /**
     * Chooses the gpsd server. Throws {@link IllegalArgumentException}, changing nothing, unless the host is a
     * non-blank name of at most 253 characters without whitespace and the port is 1 to 65535.
     */
    public synchronized void setGpsd(String host, int port) {
        if (!validGpsdHost(host)) {
            throw new IllegalArgumentException("not a valid gpsd host");
        }
        if (!validGpsdPort(port)) {
            throw new IllegalArgumentException("gpsd port must be 1 to 65535");
        }
        this.gpsdHost = host;
        this.gpsdPort = port;
    }

    private static boolean validGpsdHost(String host) {
        if (host == null || host.isEmpty() || host.length() > 253) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            if (Character.isWhitespace(host.charAt(i)) || Character.isISOControl(host.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean validGpsdPort(int port) {
        return port >= 1 && port <= 65535;
    }

    /** True if only keys typed into the panel count: the environment and the keys file are ignored for every key. */
    public synchronized boolean customKeysOnly() {
        return customKeysOnly;
    }

    public synchronized void setCustomKeysOnly(boolean v) {
        this.customKeysOnly = v;
    }

    /** True if keys typed into the panel are kept on this computer between runs (never in these settings). */
    public synchronized boolean rememberKeys() {
        return rememberKeys;
    }

    public synchronized void setRememberKeys(boolean v) {
        this.rememberKeys = v;
    }

    /** The file API keys are read from when they are not in the environment; {@code ~} means the home folder. */
    public synchronized String keysFile() {
        return keysFile;
    }

    /** Sets the keys file. Blank restores the default; control characters (such as a line break) are rejected. */
    public synchronized void setKeysFile(String path) {
        this.keysFile = cleanKeysFile(path);
    }

    private static String cleanKeysFile(String path) {
        String p = path == null ? "" : path.strip();
        if (p.isEmpty()) {
            return DEFAULT_KEYS_FILE;
        }
        for (int i = 0; i < p.length(); i++) {
            if (Character.isISOControl(p.charAt(i))) {
                throw new IllegalArgumentException("the path has a control character in it");
            }
        }
        return p.length() > 4096 ? DEFAULT_KEYS_FILE : p;
    }

    public synchronized double sendRate() {
        return sendRate;
    }

    /** Events per second, above 0 and at most 1000. */
    public synchronized void setSendRate(double perSecond) {
        if (!(perSecond > 0 && perSecond <= MAX_SEND_RATE)) {
            throw new IllegalArgumentException("send rate must be above 0 and at most " + MAX_SEND_RATE);
        }
        this.sendRate = perSecond;
    }

    /** Replaces every choice here with the ones in {@code other}. */
    public void apply(Settings other) {
        String json = other.toJson(); // a consistent snapshot of the other, taken without holding both locks
        Settings copy = fromJson(json);
        synchronized (this) {
            this.localOutput = copy.localOutput;
            this.serverOutput = copy.serverOutput;
            this.mode = copy.mode;
            this.pin = copy.pin;
            this.radiusKm = copy.radiusKm;
            this.enabledFeeds = copy.enabledFeeds;
            this.sendRate = copy.sendRate;
            this.gpsdHost = copy.gpsdHost;
            this.gpsdPort = copy.gpsdPort;
            this.keysFile = copy.keysFile;
            this.customKeysOnly = copy.customKeysOnly;
            this.rememberKeys = copy.rememberKeys;
        }
    }

    public synchronized String toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("localOutput", localOutput);
        m.put("serverOutput", serverOutput);
        m.put("mode", mode.name());
        m.put("pinLat", pin == null ? null : pin.lat());
        m.put("pinLon", pin == null ? null : pin.lon());
        m.put("radiusKm", radiusKm);
        m.put("enabledFeeds", new ArrayList<>(enabledFeeds));
        m.put("sendRate", sendRate);
        m.put("gpsdHost", gpsdHost);
        m.put("gpsdPort", gpsdPort);
        m.put("keysFile", keysFile);
        m.put("customKeysOnly", customKeysOnly);
        m.put("rememberKeys", rememberKeys);
        return Json.write(m);
    }

    /**
     * Reads settings written by {@link #toJson()}. Null, empty or unreadable text gives the defaults; unknown
     * keys, wrong types and out-of-range values are ignored one by one; a radius outside 1..2000 is clamped.
     */
    public static Settings fromJson(String text) {
        Settings s = new Settings();
        if (text == null || text.isBlank()) {
            return s;
        }
        Map<String, Object> m;
        try {
            m = Feeds.asMap(Json.parse(text));
        } catch (IllegalArgumentException e) {
            return s;
        }
        if (m == null) {
            return s;
        }
        if (m.get("localOutput") instanceof Boolean b) {
            s.localOutput = b;
        }
        if (m.get("serverOutput") instanceof Boolean b) {
            s.serverOutput = b;
        }
        if (m.get("mode") instanceof String name) {
            try {
                s.mode = PositionMode.valueOf(name);
            } catch (IllegalArgumentException ignored) {
                // keep the default
            }
        }
        Double lat = Json.num(m.get("pinLat"));
        Double lon = Json.num(m.get("pinLon"));
        if (lat != null && lon != null) {
            try {
                s.pin = new Fix(lat, lon);
            } catch (IllegalArgumentException ignored) {
                // an invalid pin is dropped whole
            }
        }
        Double radius = Json.num(m.get("radiusKm"));
        if (radius != null && !radius.isNaN() && !radius.isInfinite()) {
            s.radiusKm = clampRadius(radius);
        }
        if (m.get("enabledFeeds") instanceof List<?> list) {
            List<String> names = new ArrayList<>();
            for (Object o : list) {
                if (o instanceof String n) {
                    names.add(n);
                }
            }
            s.setEnabledFeeds(names);
        }
        Double rate = Json.num(m.get("sendRate"));
        if (rate != null && rate > 0 && rate <= MAX_SEND_RATE) {
            s.sendRate = rate;
        }
        if (m.get("gpsdHost") instanceof String host && validGpsdHost(host)) {
            s.gpsdHost = host;
        }
        Double port = Json.num(m.get("gpsdPort"));
        if (port != null && port == Math.rint(port) && validGpsdPort((int) Math.min(port, Integer.MAX_VALUE))) {
            s.gpsdPort = (int) Math.rint(port);
        }
        if (m.get("keysFile") instanceof String path) {
            try {
                s.keysFile = cleanKeysFile(path);
            } catch (IllegalArgumentException ignored) {
                // keep the default
            }
        }
        if (m.get("customKeysOnly") instanceof Boolean b) {
            s.customKeysOnly = b;
        }
        if (m.get("rememberKeys") instanceof Boolean b) {
            s.rememberKeys = b;
        }
        return s;
    }
}

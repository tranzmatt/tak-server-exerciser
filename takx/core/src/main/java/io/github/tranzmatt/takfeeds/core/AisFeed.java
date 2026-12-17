package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * Live ships from AIS through the aisstream.io WebSocket (free API key), ported from the Python tool's
 * {@code ais.py}. The connection stays open and ships appear as they transmit; the subscription follows the user's
 * position. Static data (name, type, destination) arrives separately and is merged into later position reports.
 *
 * <p>The key travels in the subscribe message, never in the URL; it is read from the {@link KeyLookup} every time
 * the feed connects, and every error goes through the controller's masking.
 */
public final class AisFeed implements StreamFeed {
    public static final String KEY_NAME = "AISSTREAM_API_KEY";
    private static final String URL = "wss://stream.aisstream.io/v0/stream";
    private static final List<String> POSITION_TYPES =
            List.of("PositionReport", "StandardClassBPositionReport", "ExtendedClassBPositionReport");
    private static final double RADIUS_KM = 60;
    private static final double MIN_UPDATE_SECONDS = 15;
    private static final double FORGET_AFTER_SECONDS = 3600;
    private static final double PRUNE_EVERY_SECONDS = 60;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30); // aisstream can take 10 s to answer
    private static final Duration LISTEN = Duration.ofSeconds(2);
    private static final Map<Integer, String> NAV_STATUS = Map.ofEntries(Map.entry(0, "under way (engine)"),
            Map.entry(1, "at anchor"), Map.entry(2, "not under command"), Map.entry(3, "restricted manoeuvrability"),
            Map.entry(4, "constrained by draught"), Map.entry(5, "moored"), Map.entry(6, "aground"),
            Map.entry(7, "fishing"), Map.entry(8, "under way (sailing)"), Map.entry(11, "towing astern"),
            Map.entry(12, "pushing/towing alongside"), Map.entry(14, "AIS-SART active"));
    private static final Map<Integer, String> SPECIAL_TYPES = Map.ofEntries(Map.entry(30, "fishing"),
            Map.entry(31, "towing"), Map.entry(32, "towing (large)"), Map.entry(33, "dredging"),
            Map.entry(34, "diving ops"), Map.entry(35, "military"), Map.entry(36, "sailing"),
            Map.entry(37, "pleasure craft"), Map.entry(50, "pilot vessel"), Map.entry(51, "search and rescue"),
            Map.entry(52, "tug"), Map.entry(53, "port tender"), Map.entry(55, "law enforcement"));

    private record ShipStatic(String name, Object type, String dest, String call, Object imo, Map<?, ?> dim) {}

    private final WebSocketConnector connector;
    private final FeedOptions options;
    private final KeyLookup keys;
    private final LongSupplier nanoClock;
    private final Map<Long, ShipStatic> statics = new HashMap<>(); // kept across reconnects
    private final Map<Long, Double> lastSent = new HashMap<>();
    private final Map<Long, Double> lastHeard = new HashMap<>(); // every ship in the two maps above is in here
    private double lastPrune = Double.NEGATIVE_INFINITY;
    private volatile Runnable onMove = () -> { };

    public AisFeed(WebSocketConnector connector, FeedOptions options, KeyLookup keys) {
        this(connector, options, keys, System::nanoTime);
    }

    AisFeed(WebSocketConnector connector, FeedOptions options, KeyLookup keys, LongSupplier nanoClock) {
        this.connector = connector;
        this.options = options;
        this.keys = keys;
        this.nanoClock = nanoClock;
    }

    /** Runs on the stream thread each time the subscription moves to a new place. */
    public void onMove(Runnable listener) {
        onMove = listener;
    }

    @Override
    public String name() {
        return "ais";
    }

    @Override
    public String description() {
        return "Live ships (AIS) from aisstream.io";
    }

    @Override
    public Optional<String> blocker() {
        return keys.get(KEY_NAME).isPresent() ? Optional.empty() : Optional.of("needs an AISstream key");
    }

    // ---- one connection --------------------------------------------------------------------------------------

    @Override
    public void session(StreamContext ctx) throws Exception {
        List<Area> areas = ctx.areas();
        if (areas.isEmpty()) {
            return;
        }
        String key = keys.get(KEY_NAME).orElseThrow(() -> new IOException("needs an AISstream key"));
        try (WebSocketLink link = connector.open(URL, CONNECT_TIMEOUT)) {
            List<double[]> subscribed = subscribe(link, key, areas);
            ctx.connected();
            long checked = nanoClock.getAsLong();
            while (!ctx.stopped()) {
                String raw = null;
                try {
                    raw = link.receive(LISTEN);
                } catch (TimeoutException quiet) {
                    // nothing to handle, but the area may have moved
                }
                // Busy water may never be quiet, so the check also runs on the clock while messages keep coming.
                if (raw == null || nanoClock.getAsLong() - checked >= LISTEN.toNanos()) {
                    checked = nanoClock.getAsLong();
                    List<Area> now = ctx.areas();
                    if (!now.isEmpty() && moved(now, subscribed)) {
                        subscribed = subscribe(link, key, now);
                        onMove.run();
                    }
                }
                if (raw == null) {
                    continue;
                }
                Object message;
                try {
                    message = Json.parse(raw);
                } catch (RuntimeException unreadable) {
                    continue;
                }
                if (message instanceof Map<?, ?> m && m.containsKey("error")) {
                    throw new IOException("aisstream error: " + m.get("error"));
                }
                handle(message, nanoClock.getAsLong() / 1e9).ifPresent(ev -> ctx.emit(List.of(ev)));
            }
        }
    }

    private static List<double[]> subscribe(WebSocketLink link, String key, List<Area> areas) throws IOException {
        List<Object> boxes = new ArrayList<>();
        List<double[]> centres = new ArrayList<>();
        for (Area a : areas) {
            double[] b = Geo.bbox(a.lat(), a.lon(), Math.min(a.radiusKm(), RADIUS_KM)); // west, south, east, north
            boxes.add(List.of(List.of(b[1], b[0]), List.of(b[3], b[2])));
            centres.add(new double[] {a.lat(), a.lon()});
        }
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("APIKey", key);
        msg.put("BoundingBoxes", boxes);
        List<Object> types = new ArrayList<>(POSITION_TYPES);
        types.add("ShipStaticData");
        msg.put("FilterMessageTypes", types);
        link.send(Json.write(msg));
        return centres;
    }

    private static boolean moved(List<Area> now, List<double[]> old) {
        if (now.size() != old.size()) {
            return true;
        }
        for (int i = 0; i < now.size(); i++) {
            if (Geo.distanceKm(now.get(i).lat(), now.get(i).lon(), old.get(i)[0], old.get(i)[1]) > RADIUS_KM * 0.25) {
                return true;
            }
        }
        return false;
    }

    // ---- messages --------------------------------------------------------------------------------------------

    synchronized int trackedShips() {
        return lastHeard.size();
    }

    /** Drops ships that have been silent for a long time, so a long run does not keep every ship ever seen. */
    private void forgetSilentShips(double now) {
        if (now - lastPrune < PRUNE_EVERY_SECONDS) {
            return;
        }
        lastPrune = now;
        lastHeard.values().removeIf(heard -> now - heard > FORGET_AFTER_SECONDS);
        statics.keySet().retainAll(lastHeard.keySet());
        lastSent.keySet().retainAll(lastHeard.keySet());
    }

    /** Turns one decoded aisstream message into an event, or nothing (static data is remembered for later). */
    synchronized Optional<CotEvent> handle(Object message, double nowSeconds) {
        if (!(message instanceof Map<?, ?> msg)) {
            return Optional.empty();
        }
        String kind = msg.get("MessageType") instanceof String s ? s : null;
        Map<?, ?> meta = map(msg.get("MetaData"));
        Map<?, ?> body = kind == null ? Map.of() : map(map(msg.get("Message")).get(kind));
        Long mmsi = mmsi(meta.get("MMSI"), body.get("UserID"));
        if (mmsi == null) {
            return Optional.empty();
        }
        forgetSilentShips(nowSeconds);
        lastHeard.put(mmsi, nowSeconds);
        if ("ShipStaticData".equals(kind)) {
            statics.put(mmsi, new ShipStatic(text(body.get("Name")), body.get("Type"), text(body.get("Destination")),
                    text(body.get("CallSign")), body.get("ImoNumber"), map(body.get("Dimension"))));
            return Optional.empty();
        }
        if (kind == null || !POSITION_TYPES.contains(kind)) {
            return Optional.empty();
        }
        return position(mmsi, meta, body, nowSeconds);
    }

    private Optional<CotEvent> position(long mmsi, Map<?, ?> meta, Map<?, ?> body, double now) {
        Object latRaw = meta.containsKey("latitude") ? meta.get("latitude") : body.get("Latitude");
        Object lonRaw = meta.containsKey("longitude") ? meta.get("longitude") : body.get("Longitude");
        Double lat = Json.num(latRaw);
        Double lon = Json.num(lonRaw);
        if (lat == null || lon == null || Math.abs(lat) > 90 || Math.abs(lon) > 180) { // 91 / 181 mean "not available"
            return Optional.empty();
        }
        Double last = lastSent.get(mmsi);
        if (now - (last == null ? -1e9 : last) < MIN_UPDATE_SECONDS) {
            return Optional.empty();
        }
        lastSent.put(mmsi, now);
        ShipStatic st = statics.get(mmsi);
        String name = text(meta.get("ShipName"));
        if (name.isEmpty() && st != null) {
            name = st.name();
        }
        Double sog = Json.num(body.get("Sog"));
        if (sog != null && !(sog < 102.3)) {
            sog = null;
        }
        Double cogRaw = Json.num(body.get("Cog"));
        Double hdg = Json.num(body.get("TrueHeading"));
        Double cog = cogRaw != null && cogRaw < 360 ? cogRaw : hdg != null && hdg < 360 ? hdg : null;
        Integer stype = st == null ? null : asInt(st.type());
        List<String> parts = new ArrayList<>();
        parts.add("MMSI " + mmsi);
        parts.add(shipTypeName(stype));
        if (st != null && !st.call().isEmpty()) {
            parts.add("call " + st.call());
        }
        if (st != null && truthy(st.imo())) {
            parts.add("IMO " + plain(st.imo()));
        }
        Integer nav = asInt(body.get("NavigationalStatus"));
        String status = nav == null ? null : NAV_STATUS.get(nav);
        if (status != null) {
            parts.add(status);
        }
        if (sog != null) {
            parts.add(Fmt.fixed(sog, 1) + " kt");
        }
        if (st != null && !st.dest().isEmpty()) {
            parts.add("to " + st.dest());
        }
        if (st != null) {
            double length = orZero(st.dim().get("A")) + orZero(st.dim().get("B"));
            if (length != 0) {
                parts.add(plain(length) + " m");
            }
        }
        try {
            // a-n-S-X-M draws as a ship in ATAK and TAKX; a-n-S-X and a-n-S-C-M are plain blocks. The kind of ship
            // (tug, cargo, pleasure craft ...) is in the remarks.
            return Optional.of(CotEvent.builder("exerciser-ais-" + mmsi, "a-n-S-X-M", lat, lon)
                    .ce(30.0)
                    .how("m-g")
                    .callsign(name.isEmpty() ? String.valueOf(mmsi) : name)
                    .remarks(String.join(" | ", parts))
                    .course(cog)
                    .speedMs(sog == null ? null : sog * Geo.KNOTS_TO_MS)
                    .staleSeconds(options.staleSeconds())
                    .build());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    static String shipTypeName(Integer t) {
        if (t == null) {
            return "unknown";
        }
        String special = SPECIAL_TYPES.get(t);
        if (special != null) {
            return special;
        }
        if (t < 60) {
            return "other";
        }
        return switch (t / 10) {
            case 6 -> "passenger";
            case 7 -> "cargo";
            case 8 -> "tanker";
            default -> "other";
        };
    }

    // ---- reading loosely typed JSON ------------------------------------------------------------------------------

    private static Map<?, ?> map(Object o) {
        return o instanceof Map<?, ?> m ? m : Map.of();
    }

    private static String text(Object o) {
        return o instanceof String s ? s.strip() : "";
    }

    private static boolean truthy(Object o) {
        if (o instanceof Number n) {
            return n.doubleValue() != 0;
        }
        return o instanceof String s && !s.isEmpty();
    }

    private static double orZero(Object o) {
        Double d = Json.num(o);
        return d == null ? 0 : d;
    }

    private static Integer asInt(Object o) {
        Double d = Json.num(o);
        return d == null || d != Math.rint(d) || Math.abs(d) > 1e9 ? null : Integer.valueOf((int) (double) d);
    }

    /** 9876543.0 prints as 9876543, like the integer the service sends. */
    private static String plain(Object o) {
        Double d = Json.num(o);
        if (d == null) {
            return String.valueOf(o);
        }
        return d == Math.rint(d) && Math.abs(d) < 1e15 ? String.valueOf((long) (double) d) : String.valueOf(d);
    }

    private static Long mmsi(Object preferred, Object fallback) {
        Object v = truthy(preferred) ? preferred : fallback;
        if (v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) {
            return n.longValue();
        }
        if (v instanceof String s) {
            try {
                return Long.parseLong(s.strip());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }
}

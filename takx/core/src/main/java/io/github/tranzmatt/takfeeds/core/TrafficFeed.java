package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Live traffic incidents from the TomTom Traffic Incident Details API (free API key), ported from the Python
 * tool's {@code tomtom.py}: crashes, closures, jams and roadworks as map markers. The key is read from the
 * {@link KeyLookup} at every fetch, so a key typed after start-up is used at the next poll. The key travels in the
 * query string; every message that can carry a URL goes through {@link Secrets#redact}.
 */
public final class TrafficFeed implements Feed {
    public static final String KEY_NAME = "TOMTOM_API_KEY";
    private static final String URL = "https://api.tomtom.com/traffic/services/5/incidentDetails";
    private static final String FIELDS = "{incidents{type,geometry{type,coordinates},properties{id,iconCategory,"
            + "magnitudeOfDelay,events{description,code,iconCategory},startTime,endTime,from,to,length,delay,roadNumbers}}}";
    private static final double RADIUS_KM = 40;
    private static final double MAX_TILE_KM = 90.0; // the API limits each request's bounding box to roughly 10,000 km2
    private static final Map<Integer, String> CATEGORIES = Map.ofEntries(
            Map.entry(0, "Incident"), Map.entry(1, "Accident"), Map.entry(2, "Fog"), Map.entry(3, "Dangerous conditions"),
            Map.entry(4, "Rain"), Map.entry(5, "Ice"), Map.entry(6, "Traffic jam"), Map.entry(7, "Lane closed"),
            Map.entry(8, "Road closed"), Map.entry(9, "Road works"), Map.entry(10, "Wind"), Map.entry(11, "Flooding"),
            Map.entry(14, "Broken-down vehicle"));
    private static final Map<Integer, Integer> CATEGORY_COLORS = Map.ofEntries(
            Map.entry(1, Geo.MAGENTA), Map.entry(2, Geo.CYAN), Map.entry(3, Geo.ORANGE), Map.entry(4, Geo.BLUE),
            Map.entry(5, Geo.CYAN), Map.entry(7, Geo.ORANGE), Map.entry(8, Geo.RED), Map.entry(9, Geo.YELLOW),
            Map.entry(10, Geo.CYAN), Map.entry(11, Geo.BLUE), Map.entry(14, Geo.PURPLE));
    private static final Map<Integer, Integer> JAM_COLORS = Map.of(3, Geo.RED, 2, Geo.ORANGE, 1, Geo.AMBER);
    private static final Map<Integer, String> TAGS = Map.ofEntries(
            Map.entry(0, "ALERT"), Map.entry(1, "CRASH"), Map.entry(2, "FOG"), Map.entry(3, "HAZARD"), Map.entry(4, "RAIN"),
            Map.entry(5, "ICE"), Map.entry(6, "JAM"), Map.entry(7, "LANE"), Map.entry(8, "CLOSED"), Map.entry(9, "WORKS"),
            Map.entry(10, "WIND"), Map.entry(11, "FLOOD"), Map.entry(14, "BROKEN"));
    private static final Map<Integer, String> MAGNITUDE = Map.of(
            0, "unknown", 1, "minor", 2, "moderate", 3, "major", 4, "closure/undefined");

    private final HttpSource http;
    private final FeedOptions options;
    private final KeyLookup keys;
    private final Clock clock;
    /** uid to a direction-independent signature, kept across polls like the Python tool does. */
    private final Map<String, String> signatures = new HashMap<>();

    public TrafficFeed(HttpSource http, FeedOptions options, KeyLookup keys) {
        this(http, options, keys, Clock.systemUTC());
    }

    TrafficFeed(HttpSource http, FeedOptions options, KeyLookup keys, Clock clock) {
        this.http = http;
        this.options = options;
        this.keys = keys;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "traffic";
    }

    @Override
    public Duration defaultInterval() {
        return options.interval();
    }

    @Override
    public String description() {
        return "Live traffic incidents: crashes, closures, jams, roadworks (TomTom)";
    }

    @Override
    public Optional<String> blocker() {
        return keys.get(KEY_NAME).isPresent() ? Optional.empty() : Optional.of("needs a TomTom key");
    }

    @Override
    public synchronized List<CotEvent> fetch(List<Area> areas) throws Exception {
        String key = keys.get(KEY_NAME).orElseThrow(() -> new IOException("needs a TomTom key"));
        Map<String, CotEvent> events = new LinkedHashMap<>();
        for (Area area : areas) {
            for (double[] tile : tiles(area)) {
                Map<String, String> params = new LinkedHashMap<>();
                params.put("key", key);
                params.put("bbox", Fmt.fixed(tile[0], 5) + "," + Fmt.fixed(tile[1], 5) + "," + Fmt.fixed(tile[2], 5) + ","
                        + Fmt.fixed(tile[3], 5));
                params.put("fields", FIELDS);
                params.put("language", "en-GB");
                params.put("timeValidityFilter", "present");
                Map<String, Object> data = Feeds.getObject(http, URL, params);
                Object list = data.get("incidents");
                if (list instanceof List<?> incidents) {
                    for (Object o : incidents) {
                        Map<String, Object> inc = Feeds.asMap(o);
                        CotEvent ev = inc == null ? null : toEvent(inc);
                        if (ev != null) {
                            events.put(ev.uid(), ev);
                        }
                    }
                }
            }
        }
        List<CotEvent> merged = mergeDirections(new ArrayList<>(events.values()));
        return merged.size() > options.maxEntities() ? new ArrayList<>(merged.subList(0, options.maxEntities())) : merged;
    }

    /** Bounding boxes {minLon, minLat, maxLon, maxLat} covering the area, each within the API limit. */
    private static List<double[]> tiles(Area area) {
        double r = Math.min(area.radiusKm(), RADIUS_KM);
        double[] b = Geo.bbox(area.lat(), area.lon(), r);
        int n = Math.max(1, (int) Math.ceil(2 * r / MAX_TILE_KM));
        double dlon = (b[2] - b[0]) / n;
        double dlat = (b[3] - b[1]) / n;
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                out.add(new double[] {b[0] + i * dlon, b[1] + j * dlat, b[0] + (i + 1) * dlon, b[1] + (j + 1) * dlat});
            }
        }
        return out;
    }

    /** Closures and roadworks are reported once per direction: keep one (the smallest uid, so it is stable). */
    private List<CotEvent> mergeDirections(List<CotEvent> events) {
        Map<String, CotEvent> best = new LinkedHashMap<>();
        for (CotEvent ev : events) {
            String sig = signatures.getOrDefault(ev.uid(), ev.uid());
            CotEvent have = best.get(sig);
            if (have == null || ev.uid().compareTo(have.uid()) < 0) {
                best.put(sig, ev);
            }
        }
        List<CotEvent> out = new ArrayList<>(best.values());
        out.sort((a, b) -> a.uid().compareTo(b.uid()));
        return out;
    }

    private CotEvent toEvent(Map<String, Object> inc) {
        Map<String, Object> props = Feeds.asMap(inc.get("properties"));
        if (props == null) {
            props = Map.of();
        }
        Object iid = props.get("id");
        List<List<Object>> coords = coords(Feeds.asMap(inc.get("geometry")));
        if (!Feeds.truthy(iid) || coords.isEmpty()) {
            return null;
        }
        int category = intOr(props.get("iconCategory"), 0);
        int magnitude = intOr(props.get("magnitudeOfDelay"), 0);
        List<Object> mid = coords.get(coords.size() / 2);
        Double lon = Json.num(mid.get(0));
        Double lat = Json.num(mid.get(1));
        if (lon == null || lat == null) {
            return null;
        }
        List<String> roadList = new ArrayList<>();
        if (props.get("roadNumbers") instanceof List<?> rn) {
            for (Object r : rn) {
                roadList.add(Feeds.pyStr(r));
            }
        }
        String roads = String.join(", ", roadList);
        String label = CATEGORIES.getOrDefault(category, "Incident");
        String from = Feeds.truthy(props.get("from")) ? Feeds.pyStr(props.get("from")) : null;
        String to = Feeds.truthy(props.get("to")) ? Feeds.pyStr(props.get("to")) : null;
        Double delay = props.get("delay") instanceof Number n ? n.doubleValue() : null;
        List<String> ends = new ArrayList<>();
        if (from != null) {
            ends.add(from);
        }
        if (to != null) {
            ends.add(to);
        }
        String where = !roads.isEmpty() ? roads : String.join(" – ", ends);
        String delayTxt = delay != null && delay >= 60 ? " +" + Fmt.fixed(delay / 60, 0) + "min" : "";
        String title = ("[" + TAGS.getOrDefault(category, TAGS.get(0)) + "] " + where + delayTxt).strip();

        List<String> descs = new ArrayList<>();
        if (props.get("events") instanceof List<?> evs) {
            for (Object e : evs) {
                Map<String, Object> em = Feeds.asMap(e);
                if (em != null && Feeds.truthy(em.get("description"))) {
                    descs.add(Feeds.pyStr(em.get("description")));
                }
            }
        }
        List<String> parts = new ArrayList<>();
        parts.add(descs.isEmpty() ? label : String.join(", ", descs));
        if (from != null || to != null) {
            parts.add((from != null ? from : "?") + " to " + (to != null ? to : "?"));
        }
        if (Feeds.truthy(props.get("length")) && props.get("length") instanceof Number len) {
            parts.add(Fmt.fixed(len.doubleValue() / 1609.34, 1) + " mi affected");
        }
        parts.add("severity " + (MAGNITUDE.containsKey(magnitude) ? MAGNITUDE.get(magnitude) : String.valueOf(magnitude)));
        Object end = props.get("endTime");
        if (Feeds.truthy(end)) {
            parts.add("until " + Feeds.pyStr(end));
        }
        double stale = options.staleSeconds();
        if (Feeds.truthy(end)) {
            try {
                OffsetDateTime t = OffsetDateTime.parse(Feeds.pyStr(end).replace("Z", "+00:00"));
                double left = Duration.between(clock.instant(), t.toInstant()).toNanos() / 1e9;
                stale = Math.min(stale, Math.max(left, 60.0));
            } catch (DateTimeParseException e) {
                // an unreadable end time just means the normal stale time applies
            }
        }
        String uid = "exerciser-traffic-" + Feeds.pyStr(iid);
        List<String> ends2 = new ArrayList<>(new TreeSet<>(ends));
        signatures.put(uid, category + "|" + ends2 + "|" + rounded(lat) + "|" + rounded(lon)); // ~1 km
        try {
            int color = category == 6 ? JAM_COLORS.getOrDefault(magnitude, Geo.AMBER) : CATEGORY_COLORS.getOrDefault(category, Geo.ORANGE);
            return CotEvent.builder(uid, "b-m-p-s-m", lat, lon)
                    .how("h-e")
                    .color(color)
                    .callsign(title)
                    .remarks(String.join(" | ", parts))
                    .staleSeconds(stale)
                    .build();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Python's {@code round(v, 2)} as text, with negative zero written as zero so equal positions give equal text. */
    private static String rounded(double v) {
        String s = Fmt.fixed(v, 2);
        return s.equals("-0.00") ? "0.00" : s;
    }

    private static int intOr(Object o, int fallback) {
        return o instanceof Number n ? n.intValue() : fallback;
    }

    /** The geometry's points as [lon, lat] lists: Point, LineString and MultiLineString are understood. */
    private static List<List<Object>> coords(Map<String, Object> geom) {
        if (geom == null) {
            return List.of();
        }
        Object c = geom.get("coordinates");
        Object type = geom.get("type");
        List<List<Object>> out = new ArrayList<>();
        if (!(c instanceof List<?> list) || list.isEmpty()) {
            return out;
        }
        if ("Point".equals(type)) {
            out.add(asPoint(list));
        } else if ("LineString".equals(type)) {
            for (Object p : list) {
                if (p instanceof List<?> pl) {
                    out.add(asPoint(pl));
                }
            }
        } else if ("MultiLineString".equals(type)) {
            for (Object line : list) {
                if (line instanceof List<?> ll) {
                    for (Object p : ll) {
                        if (p instanceof List<?> pl) {
                            out.add(asPoint(pl));
                        }
                    }
                }
            }
        }
        out.removeIf(p -> p.size() < 2);
        return out;
    }

    private static List<Object> asPoint(List<?> p) {
        return new ArrayList<>(p);
    }
}

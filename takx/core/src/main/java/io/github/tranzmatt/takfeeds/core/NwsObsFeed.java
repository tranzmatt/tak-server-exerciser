package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Current conditions from nearby US National Weather Service stations. Port of {@code nws_obs.py}. */
public final class NwsObsFeed implements Feed {
    private static final String API = "https://api.weather.gov";
    private static final double KMH_TO_KT = 0.539957;
    private static final double PA_TO_INHG = 0.0002953;
    private static final double M_TO_MI = 0.000621371;
    private static final int MAX_STATIONS = 15;
    private static final Duration MAX_AGE = Duration.ofHours(3);
    private static final DateTimeFormatter HOUR_MINUTE = DateTimeFormatter.ofPattern("HH:mm'Z'");
    private static final List<String> COMPASS = List.of(
            "N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW");

    private record Station(String id, String name, double lat, double lon) {}

    private final HttpSource http;
    private final FeedOptions options;
    private final Supplier<Instant> clock;
    private final Map<String, List<Station>> stationsByArea = new HashMap<>();

    public NwsObsFeed(HttpSource http, FeedOptions options) {
        this(http, options, Instant::now);
    }

    NwsObsFeed(HttpSource http, FeedOptions options, Supplier<Instant> clock) {
        this.http = http;
        this.options = options;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "nws_obs";
    }

    @Override
    public Duration defaultInterval() {
        return Duration.ofSeconds(600);
    }

    @Override
    public String description() {
        return "Current conditions at nearby airports and stations (US National Weather Service)";
    }

    @Override
    public synchronized List<CotEvent> fetch(List<Area> areas) throws IOException {
        Map<String, Station> stations = new LinkedHashMap<>();
        boolean answered = false;
        IOException failure = null;
        for (Area area : areas) {
            try {
                for (Station s : nearbyStations(area)) {
                    stations.putIfAbsent(s.id(), s);
                }
                answered = true;
            } catch (RateLimitedException e) {
                throw e;
            } catch (IOException e) {
                failure = e; // outside NWS coverage, or a passing error
            }
        }
        if (!answered && failure != null) {
            throw failure;
        }
        List<CotEvent> events = new ArrayList<>();
        answered = false;
        failure = null;
        for (Station station : stations.values()) {
            Feeds.checkStopped();
            Map<String, Object> observation;
            try {
                observation = get(API + "/stations/" + station.id() + "/observations/latest", Map.of());
            } catch (RateLimitedException e) {
                throw e;
            } catch (IOException e) {
                failure = e;
                continue;
            }
            answered = true;
            CotEvent event = toEvent(station, map(observation.get("properties")));
            if (event != null && events.size() < options.maxEntities()) {
                events.add(event);
            }
        }
        if (!answered && failure != null) {
            throw failure;
        }
        return events;
    }

    /** A GET whose unusable URL (built from data the service sent) counts as a failed request. */
    private Map<String, Object> get(String url, Map<String, String> params) throws IOException {
        try {
            return Feeds.getObject(http, url, params);
        } catch (IllegalArgumentException e) {
            throw new IOException("GET " + url + " is not a usable address", e);
        }
    }

    private List<Station> nearbyStations(Area area) throws IOException {
        // the station list changes rarely: one per area, to a tenth of a degree
        String key = Fmt.fixed(area.lat(), 1) + "," + Fmt.fixed(area.lon(), 1);
        List<Station> found = stationsByArea.get(key);
        if (found == null) {
            found = stationsAt(area);
            stationsByArea.put(key, found);
        }
        return found.stream()
                .filter(s -> distance(area, s) <= area.radiusKm())
                .sorted(Comparator.<Station>comparingDouble(s -> distance(area, s)).thenComparing(Station::id))
                .limit(MAX_STATIONS)
                .toList();
    }

    private static double distance(Area area, Station s) {
        return Geo.distanceKm(area.lat(), area.lon(), s.lat(), s.lon());
    }

    private List<Station> stationsAt(Area area) throws IOException {
        Feeds.checkStopped();
        Map<String, Object> point = get(API + "/points/" + Fmt.fixed(area.lat(), 4) + "," + Fmt.fixed(area.lon(), 4), Map.of());
        if (!(map(point.get("properties")).get("observationStations") instanceof String url)) {
            throw new IOException("the weather service named no station list for this position");
        }
        Feeds.checkStopped();
        List<Station> found = new ArrayList<>();
        if (get(url, Map.of("limit", "50")).get("features") instanceof List<?> features) {
            for (Object o : features) {
                Map<String, Object> feature = map(o);
                Map<String, Object> props = map(feature.get("properties"));
                if (map(feature.get("geometry")).get("coordinates") instanceof List<?> c && c.size() >= 2
                        && c.get(0) instanceof Number lon && c.get(1) instanceof Number lat
                        && Math.abs(lon.doubleValue()) <= 180 && Math.abs(lat.doubleValue()) <= 90
                        && props.get("stationIdentifier") instanceof String id) {
                    String name = props.get("name") instanceof String n ? n : "";
                    found.add(new Station(id, name, lat.doubleValue(), lon.doubleValue()));
                }
            }
        }
        return found;
    }

    /** One station's latest report to a marker, or null if it has no time or is too old. */
    private CotEvent toEvent(Station station, Map<String, Object> p) {
        OffsetDateTime time;
        try {
            time = OffsetDateTime.parse(String.valueOf(p.get("timestamp")));
        } catch (DateTimeParseException e) {
            return null;
        }
        if (Duration.between(time.toInstant(), clock.get()).compareTo(MAX_AGE) > 0) {
            return null;
        }
        Double temp = value(p, "temperature");
        Double wind = value(p, "windSpeed");
        Double direction = value(p, "windDirection");
        Double gust = value(p, "windGust");
        Double pressure = value(p, "barometricPressure");
        Double humidity = value(p, "relativeHumidity");
        Double visibility = value(p, "visibility");
        List<String> title = new ArrayList<>(List.of(station.id()));
        List<String> parts = new ArrayList<>();
        if (Feeds.truthy(p.get("textDescription"))) {
            parts.add(Feeds.pyStr(p.get("textDescription")));
        }
        if (temp != null) {
            String fahrenheit = Fmt.fixed(temp * 9 / 5 + 32, 0) + "°F";
            title.add(fahrenheit);
            parts.add(Fmt.fixed(temp, 1) + "°C / " + fahrenheit);
        }
        if (wind != null) {
            double knots = wind * KMH_TO_KT;
            String w = knots < 1 ? "calm"
                    : (direction != null ? compass(direction) + " " : "") + Fmt.fixed(knots, 0) + "kt";
            if (gust != null) {
                w += " g" + Fmt.fixed(gust * KMH_TO_KT, 0);
            }
            title.add(w);
            parts.add("wind " + w);
        }
        if (pressure != null) {
            parts.add(Fmt.fixed(pressure * PA_TO_INHG, 2) + " inHg");
        }
        if (humidity != null) {
            parts.add("RH " + Fmt.fixed(humidity, 0) + "%");
        }
        if (visibility != null) {
            parts.add("vis " + Fmt.fixed(visibility * M_TO_MI, 0) + " mi");
        }
        parts.add(station.name() + " @ " + HOUR_MINUTE.format(time));
        Double elevation = value(p, "elevation");
        return CotEvent.builder("exerciser-obs-" + station.id(), "b-m-p-s-m", station.lat(), station.lon())
                .hae(elevation != null ? elevation : CotEvent.UNKNOWN)
                .how("h-e")
                .color(Geo.GREEN)
                .callsign(String.join(" ", title))
                .remarks(String.join(" | ", parts))
                .staleSeconds(options.staleSeconds())
                .build();
    }

    static String compass(double deg) {
        double turned = ((deg % 360) + 360) % 360;
        return COMPASS.get((int) (turned / 22.5 + 0.5) % 16);
    }

    private static Map<String, Object> map(Object o) {
        Map<String, Object> m = Feeds.asMap(o);
        return m == null ? Map.of() : m;
    }

    private static Double value(Map<String, Object> props, String key) {
        return Json.num(map(props.get(key)).get("value"));
    }
}

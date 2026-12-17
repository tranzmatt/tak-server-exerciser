package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Active US weather alerts from the National Weather Service (no API key). Port of {@code nws.py}: most alerts only
 * list NWS zones, so zone outlines are fetched once and drawn as shapes, with a marker at the nearest zone.
 */
public final class NwsFeed implements Feed {
    private static final String URL = "https://api.weather.gov/alerts/active";
    private static final double MIN_RING_SPAN_DEG = 0.02; // ~2 km; smaller island fragments only clutter the map
    private static final int MAX_SHAPES_PER_ALERT = 6;
    private static final int MAX_SHAPE_POINTS = 40;
    private static final int SAMPLE_RING_POINTS = 6;

    private static final DateTimeFormatter ON_THE_HOUR = DateTimeFormatter.ofPattern("EEE h a", Locale.US);
    private static final DateTimeFormatter WITH_MINUTES = DateTimeFormatter.ofPattern("EEE h:mm a", Locale.US);

    private record Colors(int stroke, int fill) {}

    private static final Map<String, Colors> COLORS = Map.of(
            "Extreme", new Colors(Geo.argb(255, 255, 0, 0), Geo.argb(60, 255, 0, 0)),
            "Severe", new Colors(Geo.argb(255, 255, 140, 0), Geo.argb(55, 255, 140, 0)),
            "Moderate", new Colors(Geo.argb(255, 255, 215, 0), Geo.argb(50, 255, 215, 0)));
    private static final Colors DEFAULT_COLORS =
            new Colors(Geo.argb(255, 70, 130, 255), Geo.argb(45, 70, 130, 255));

    private record Alert(Map<String, Object> feature, Area area) {}

    private record Near(double distanceKm, List<double[]> ring) {}

    private final HttpSource http;
    private final FeedOptions options;
    private final Supplier<Instant> clock;
    private final Map<String, List<List<double[]>>> zones = new HashMap<>(); // zone URL -> outer rings

    public NwsFeed(HttpSource http, FeedOptions options) {
        this(http, options, Instant::now);
    }

    NwsFeed(HttpSource http, FeedOptions options, Supplier<Instant> clock) {
        this.http = http;
        this.options = options;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "nws";
    }

    @Override
    public Duration defaultInterval() {
        return Duration.ofSeconds(300);
    }

    @Override
    public String description() {
        return "Active weather alerts as zone shapes and markers (US National Weather Service)";
    }

    @Override
    public synchronized List<CotEvent> fetch(List<Area> areas) throws IOException {
        List<CotEvent> events = new ArrayList<>();
        for (Alert alert : activeAlerts(areas).values()) {
            events.addAll(eventsFor(alert.feature(), alert.area()));
            if (events.size() >= options.maxEntities()) {
                return new ArrayList<>(events.subList(0, options.maxEntities()));
            }
        }
        return events;
    }

    /** Alerts by id, asked for at sample points so those anywhere in the radius are found. */
    private Map<String, Alert> activeAlerts(List<Area> areas) throws IOException {
        Map<String, Alert> alerts = new LinkedHashMap<>();
        boolean answered = false;
        IOException failure = null;
        for (Area area : areas) {
            for (double[] point : samplePoints(area)) {
                Feeds.checkStopped();
                Map<String, String> params = new LinkedHashMap<>();
                params.put("point", Fmt.fixed(point[0], 4) + "," + Fmt.fixed(point[1], 4));
                params.put("status", "actual");
                Object features;
                try {
                    features = Feeds.getObject(http, URL, params).get("features");
                } catch (RateLimitedException e) {
                    throw e;
                } catch (IOException e) {
                    failure = e; // one bad sample point should not lose the rest
                    continue;
                }
                answered = true;
                if (features instanceof List<?> list) {
                    for (Object o : list) {
                        Map<String, Object> feature = Feeds.asMap(o);
                        String id = feature == null ? null : alertId(feature);
                        if (id != null) {
                            alerts.putIfAbsent(id, new Alert(feature, area));
                        }
                    }
                }
            }
        }
        if (!answered && failure != null) {
            throw failure;
        }
        if (answered) {
            addOutlined(areas, alerts);
        }
        return alerts;
    }

    /**
     * A flood or storm warning can be drawn narrowly enough to fall between the sample points. Those carry their own
     * outline, so they are picked out of the national list by it. If that list cannot be had, the points stand.
     */
    private void addOutlined(List<Area> areas, Map<String, Alert> alerts) throws IOException {
        Feeds.checkStopped();
        Object features;
        try {
            features = Feeds.getObject(http, URL, Map.of("status", "actual")).get("features");
        } catch (RateLimitedException e) {
            throw e;
        } catch (IOException e) {
            return;
        }
        if (!(features instanceof List<?> list)) {
            return;
        }
        for (Object o : list) {
            Map<String, Object> feature = Feeds.asMap(o);
            String id = feature == null ? null : alertId(feature);
            if (id == null || alerts.containsKey(id)) {
                continue;
            }
            List<List<double[]>> outline = Geo.outerRings(Feeds.asMap(feature.get("geometry")));
            for (Area area : areas) {
                if (!near(outline, area).isEmpty()) {
                    alerts.put(id, new Alert(feature, area));
                    break;
                }
            }
        }
    }

    private static List<double[]> samplePoints(Area area) {
        List<double[]> points = new ArrayList<>();
        points.add(new double[] {area.lat(), area.lon()});
        if (area.radiusKm() > 20) {
            for (int i = 0; i < SAMPLE_RING_POINTS; i++) {
                points.add(Geo.destination(area.lat(), area.lon(), i * 360.0 / SAMPLE_RING_POINTS, area.radiusKm() * 0.6));
            }
        }
        return points;
    }

    private static Map<String, Object> properties(Map<String, Object> feature) {
        Map<String, Object> props = Feeds.asMap(feature.get("properties"));
        return props == null ? Map.of() : props;
    }

    private static String alertId(Map<String, Object> feature) {
        Object id = properties(feature).get("id");
        if (!Feeds.truthy(id)) {
            id = feature.get("id");
        }
        return Feeds.truthy(id) ? Feeds.pyStr(id) : null;
    }

    private List<List<double[]>> zoneRings(String url) throws IOException {
        List<List<double[]>> rings = zones.get(url);
        if (rings == null) {
            Feeds.checkStopped();
            try {
                rings = Geo.outerRings(Feeds.asMap(Feeds.getObject(http, url, Map.of()).get("geometry")));
            } catch (RateLimitedException e) {
                throw e;
            } catch (IOException | IllegalArgumentException e) {
                return List.of(); // not cached: tried again at the next poll
            }
            zones.put(url, rings);
        }
        return rings;
    }

    /**
     * The alert's rings that reach into the area: every zone's largest piece first, then the rest, each the
     * containing or nearest one first. Coastal zones have hundreds of island pieces, which would otherwise use up
     * the shapes of an alert.
     */
    private List<List<double[]>> ringsNear(Map<String, Object> feature, Area area) throws IOException {
        List<List<List<double[]>>> groups = new ArrayList<>();
        groups.add(Geo.outerRings(Feeds.asMap(feature.get("geometry"))));
        if (groups.get(0).isEmpty() && properties(feature).get("affectedZones") instanceof List<?> urls) {
            for (Object url : urls) {
                if (url instanceof String s) {
                    groups.add(zoneRings(s));
                }
            }
        }
        List<Near> largest = new ArrayList<>();
        List<Near> others = new ArrayList<>();
        for (List<List<double[]>> rings : groups) {
            List<Near> near = near(rings, area);
            near.stream().max(Comparator.comparingDouble(n -> Geo.area(n.ring()))).ifPresent(biggest -> {
                near.remove(biggest);
                largest.add(biggest);
            });
            others.addAll(near);
        }
        largest.sort(Comparator.comparingDouble(Near::distanceKm));
        others.sort(Comparator.comparingDouble(Near::distanceKm));
        return Stream.concat(largest.stream(), others.stream()).map(Near::ring).toList();
    }

    private static List<Near> near(List<List<double[]>> rings, Area area) {
        List<Near> near = new ArrayList<>();
        for (List<double[]> ring : rings) {
            boolean inside = Geo.pointInRing(area.lat(), area.lon(), ring);
            if (!inside && span(ring) < MIN_RING_SPAN_DEG) {
                continue;
            }
            boolean close = inside;
            for (int i = 0; !close && i < ring.size(); i += 3) {
                close = Geo.distanceKm(area.lat(), area.lon(), ring.get(i)[1], ring.get(i)[0]) <= area.radiusKm();
            }
            if (close) {
                double[] c = Geo.centroid(ring);
                near.add(new Near(inside ? 0.0 : Geo.distanceKm(area.lat(), area.lon(), c[0], c[1]), ring));
            }
        }
        return near;
    }

    /** The larger of the ring's width and height, in degrees. */
    private static double span(List<double[]> ring) {
        double span = 0;
        for (int axis = 0; axis < 2; axis++) {
            int a = axis;
            var stats = ring.stream().mapToDouble(p -> p[a]).summaryStatistics();
            span = Math.max(span, stats.getMax() - stats.getMin());
        }
        return span;
    }

    private List<CotEvent> eventsFor(Map<String, Object> feature, Area area) throws IOException {
        Map<String, Object> props = properties(feature);
        String base = "exerciser-nws-" + sha1Hex(alertId(feature)).substring(0, 16);
        double stale = staleSeconds(props);
        String eventName = Feeds.truthy(props.get("event")) ? Feeds.pyStr(props.get("event")) : "Weather alert";
        String summary = "severity " + orUnknown(props.get("severity")) + ", urgency " + orUnknown(props.get("urgency"));
        String until = until(props);
        if (!until.isEmpty()) {
            eventName += " " + until;
            summary += ", " + until;
        }
        List<String> remarks = new ArrayList<>(List.of(summary));
        for (String key : List.of("headline", "areaDesc")) {
            if (Feeds.truthy(props.get(key))) {
                remarks.add(Feeds.pyStr(props.get(key)));
            }
        }
        String text = String.join("\n", remarks);
        List<List<double[]>> rings = ringsNear(feature, area);
        double[] at = rings.isEmpty() ? new double[] {area.lat(), area.lon()} : Geo.centroid(rings.get(0));
        Colors colors = props.get("severity") instanceof String s && COLORS.containsKey(s) ? COLORS.get(s) : DEFAULT_COLORS;

        List<CotEvent> out = new ArrayList<>();
        out.add(CotEvent.builder(base, "b-m-p-s-m", at[0], at[1])
                .how("h-e").callsign(eventName).remarks(text).staleSeconds(stale).color(colors.stroke())
                .build());
        for (int i = 0; i < Math.min(rings.size(), MAX_SHAPES_PER_ALERT); i++) {
            double[] c = Geo.centroid(rings.get(i));
            List<double[]> outline = new ArrayList<>(Geo.simplifyRing(rings.get(i), MAX_SHAPE_POINTS));
            outline.add(outline.get(0)); // TAKX fills a shape only if it ends where it starts
            out.add(CotEvent.builder(base + "-s" + i, "u-d-f", c[0], c[1])
                    .how("h-e").callsign(eventName + " (zone " + (i + 1) + ")").remarks(text).staleSeconds(stale)
                    .shape(outline)
                    .strokeColor(colors.stroke()).fillColor(colors.fill())
                    .build());
        }
        return out;
    }

    /** "until Wed 7 PM" in the alert's own time zone: its end, else its expiry; empty if neither is ahead. */
    private String until(Map<String, Object> props) {
        Instant now = clock.get();
        for (String key : List.of("ends", "expires")) {
            if (props.get(key) instanceof String s) {
                try {
                    OffsetDateTime when = OffsetDateTime.parse(s);
                    if (when.toInstant().isAfter(now)) {
                        return "until " + (when.getMinute() == 0 ? ON_THE_HOUR : WITH_MINUTES).format(when);
                    }
                } catch (DateTimeParseException e) {
                    // an unreadable time counts as not given
                }
            }
        }
        return "";
    }

    private static String orUnknown(Object value) {
        return Feeds.truthy(value) ? Feeds.pyStr(value) : "?";
    }

    /**
     * Seconds until the later of the message expiry and the event's end (between a minute and a day); the feed's
     * default if both have passed or neither is given. An active alert often has an expiry in the past.
     */
    private double staleSeconds(Map<String, Object> props) {
        Instant now = clock.get();
        double left = 0;
        for (String key : List.of("expires", "ends")) {
            if (props.get(key) instanceof String s) {
                try {
                    Duration until = Duration.between(now, OffsetDateTime.parse(s).toInstant());
                    left = Math.max(left, until.toMillis() / 1000.0);
                } catch (DateTimeParseException e) {
                    // an unreadable time counts as not given
                }
            }
        }
        return left > 0 ? Math.min(Math.max(left, 60.0), 86400.0) : options.staleSeconds();
    }

    private static String sha1Hex(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java runtime has SHA-1
        }
    }
}

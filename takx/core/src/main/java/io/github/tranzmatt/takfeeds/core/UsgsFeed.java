package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Recent earthquakes from the USGS summary feed (no API key). Port of {@code usgs.py}. */
public final class UsgsFeed implements Feed {
    private static final String URL = "https://earthquake.usgs.gov/earthquakes/feed/v1.0/summary/2.5_day.geojson";
    private static final double MAX_TIME_MILLIS = 1e14; // some 3000 years; anything larger is not a date
    private static final DateTimeFormatter WHEN =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final HttpSource http;
    private final FeedOptions options;

    public UsgsFeed(HttpSource http, FeedOptions options) {
        this.http = http;
        this.options = options;
    }

    @Override
    public String name() {
        return "usgs";
    }

    @Override
    public Duration defaultInterval() {
        return Duration.ofSeconds(300);
    }

    @Override
    public String description() {
        return "Recent earthquakes (USGS)";
    }

    @Override
    public List<CotEvent> fetch(List<Area> areas) throws IOException {
        Map<String, CotEvent> events = new LinkedHashMap<>();
        if (Feeds.getObject(http, URL, Map.of()).get("features") instanceof List<?> features) {
            for (Object o : features) {
                if (events.size() >= options.maxEntities()) {
                    break;
                }
                Map<String, Object> feature = Feeds.asMap(o);
                CotEvent event = feature == null ? null : toEvent(feature, areas);
                if (event != null) {
                    events.put(event.uid(), event);
                }
            }
        }
        return new ArrayList<>(events.values());
    }

    /** One quake to a marker, or null if it lacks a position or time, or lies outside every area. */
    private CotEvent toEvent(Map<String, Object> feature, List<Area> areas) {
        Map<String, Object> geometry = Feeds.asMap(feature.get("geometry"));
        Map<String, Object> props = Feeds.asMap(feature.get("properties"));
        if (geometry == null || props == null || feature.get("id") == null
                || !(geometry.get("coordinates") instanceof List<?> c) || c.size() < 2
                || !(c.get(0) instanceof Number lonValue) || !(c.get(1) instanceof Number latValue)
                || !(props.get("time") instanceof Number time) || !(Math.abs(time.doubleValue()) < MAX_TIME_MILLIS)) {
            return null;
        }
        double lat = latValue.doubleValue();
        double lon = lonValue.doubleValue();
        if (!(Math.abs(lat) <= 90 && Math.abs(lon) <= 180)
                || areas.stream().noneMatch(a -> Geo.distanceKm(a.lat(), a.lon(), lat, lon) <= a.radiusKm())) {
            return null;
        }
        String when = WHEN.format(Instant.ofEpochMilli(time.longValue()));
        Double depthKm = c.size() > 2 ? Json.num(c.get(2)) : null;
        Double magnitude = Json.num(props.get("mag"));
        List<String> remarks = new ArrayList<>();
        remarks.add(Feeds.truthy(props.get("place")) ? Feeds.pyStr(props.get("place")) : "unknown location");
        remarks.add(when);
        if (depthKm != null) {
            remarks.add("depth " + Fmt.fixed(depthKm, 1) + " km");
        }
        if (Feeds.truthy(props.get("url"))) {
            remarks.add(Feeds.pyStr(props.get("url")));
        }
        return CotEvent.builder("exerciser-usgs-" + Feeds.pyStr(feature.get("id")), "b-m-p-s-m", lat, lon)
                .hae(depthKm != null ? -depthKm * 1000.0 : CotEvent.UNKNOWN)
                .how("h-e")
                .color(magnitude != null && magnitude >= 5 ? Geo.MAGENTA : Geo.PURPLE)
                .callsign((magnitude != null ? "M" + Fmt.fixed(magnitude, 1) : "M?") + " quake")
                .remarks(String.join(" | ", remarks))
                .staleSeconds(options.staleSeconds())
                .build();
    }
}

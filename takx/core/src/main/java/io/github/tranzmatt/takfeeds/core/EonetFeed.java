package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Open natural events (wildfires, storms, volcanoes) from NASA EONET (no API key). Port of {@code eonet.py}. */
public final class EonetFeed implements Feed {
    private static final String URL = "https://eonet.gsfc.nasa.gov/api/v3/events";
    private static final Map<String, Integer> COLORS = Map.ofEntries(
            Map.entry("wildfires", Geo.ORANGE), Map.entry("severeStorms", Geo.CYAN), Map.entry("volcanoes", Geo.RED),
            Map.entry("floods", Geo.BLUE), Map.entry("earthquakes", Geo.PURPLE), Map.entry("landslides", Geo.BROWN),
            Map.entry("drought", Geo.YELLOW), Map.entry("dustHaze", Geo.BROWN), Map.entry("seaLakeIce", Geo.CYAN),
            Map.entry("snow", Geo.CYAN), Map.entry("tempExtremes", Geo.RED), Map.entry("waterColor", Geo.BLUE),
            Map.entry("manmade", Geo.PURPLE));

    private final HttpSource http;
    private final FeedOptions options;

    public EonetFeed(HttpSource http, FeedOptions options) {
        this.http = http;
        this.options = options;
    }

    @Override
    public String name() {
        return "eonet";
    }

    @Override
    public Duration defaultInterval() {
        return Duration.ofSeconds(900);
    }

    @Override
    public String description() {
        return "Open natural events: wildfires, storms, volcanoes (NASA EONET)";
    }

    @Override
    public List<CotEvent> fetch(List<Area> areas) throws IOException {
        Map<String, CotEvent> events = new LinkedHashMap<>();
        for (Area area : areas) {
            double[] b = Geo.bbox(area.lat(), area.lon(), area.radiusKm()); // minLon, minLat, maxLon, maxLat
            Map<String, String> params = new LinkedHashMap<>();
            params.put("status", "open");
            // EONET bbox order: upper-left lon,lat then lower-right lon,lat
            params.put("bbox", Fmt.fixed(b[0], 3) + "," + Fmt.fixed(b[3], 3) + "," + Fmt.fixed(b[2], 3) + "," + Fmt.fixed(b[1], 3));
            Object list = Feeds.getObject(http, URL, params).get("events");
            if (list instanceof List<?> items) {
                for (Object o : items) {
                    Map<String, Object> event = Feeds.asMap(o);
                    CotEvent ev = event == null ? null : toEvent(event);
                    if (ev != null) {
                        events.put(ev.uid(), ev);
                    }
                    if (events.size() >= options.maxEntities()) {
                        return new ArrayList<>(events.values());
                    }
                }
            }
        }
        return new ArrayList<>(events.values());
    }

    /** One EONET event to a marker at its latest geometry, or null if it has no usable position. */
    CotEvent toEvent(Map<String, Object> event) {
        Object geometry = event.get("geometry");
        Object id = event.get("id");
        if (!(geometry instanceof List<?> geoms) || geoms.isEmpty() || !Feeds.truthy(id)) {
            return null;
        }
        Map<String, Object> latest = Feeds.asMap(geoms.get(geoms.size() - 1));
        double[] center = Geo.geometryCenter(latest);
        if (center == null) {
            return null;
        }
        List<?> categories = event.get("categories") instanceof List<?> c ? c : List.of();
        List<String> titles = new ArrayList<>();
        String firstCategory = null;
        for (int i = 0; i < categories.size(); i++) {
            Map<String, Object> cat = Feeds.asMap(categories.get(i));
            if (cat == null) {
                continue;
            }
            titles.add(Feeds.truthy(cat.get("title")) ? Feeds.pyStr(cat.get("title")) : "");
            if (i == 0 && cat.get("id") instanceof String s) {
                firstCategory = s;
            }
        }
        Object title = event.get("title");
        List<String> remarks = new ArrayList<>();
        remarks.add(Feeds.truthy(title) ? Feeds.pyStr(title) : "");
        remarks.add(String.join(", ", titles));
        if (latest.get("magnitudeValue") != null) {
            // Python would write "None" for a null unit; an empty unit is the sensible reading.
            Object unit = latest.get("magnitudeUnit");
            remarks.add((Feeds.pyStr(latest.get("magnitudeValue")) + " " + (unit == null ? "" : Feeds.pyStr(unit))).strip());
        }
        if (Feeds.truthy(latest.get("date"))) {
            remarks.add(Feeds.pyStr(latest.get("date")));
        }
        remarks.removeIf(String::isEmpty);
        String idText = Feeds.pyStr(id);
        try {
            return CotEvent.builder("exerciser-eonet-" + idText, "b-m-p-s-m", center[0], center[1])
                    .how("h-e")
                    .color(firstCategory == null ? Geo.ORANGE : COLORS.getOrDefault(firstCategory, Geo.ORANGE))
                    .callsign(Feeds.truthy(title) ? Feeds.pyStr(title) : idText)
                    .remarks(String.join(" | ", remarks))
                    .staleSeconds(options.staleSeconds())
                    .build();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}

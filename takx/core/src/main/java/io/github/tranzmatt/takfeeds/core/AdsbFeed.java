package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Live aircraft from the adsb.lol community ADS-B network (no API key). Port of the Python {@code adsb.py}. */
public final class AdsbFeed implements Feed {
    private static final String URL = "https://api.adsb.lol/v2/point/";
    private static final int MAX_NM = 250;

    private final HttpSource http;
    private final FeedOptions options;

    public AdsbFeed(HttpSource http, FeedOptions options) {
        this.http = http;
        this.options = options;
    }

    @Override
    public String name() {
        return "adsb";
    }

    @Override
    public Duration defaultInterval() {
        return Duration.ofSeconds(15);
    }

    @Override
    public String description() {
        return "Live aircraft positions (ADS-B) from adsb.lol";
    }

    @Override
    public List<CotEvent> fetch(List<Area> areas) throws IOException {
        Map<String, CotEvent> events = new LinkedHashMap<>();
        for (Area area : areas) {
            double nm = Math.rint(area.radiusKm() / Geo.KM_PER_NM); // half-even, like Python's round()
            int miles = (int) Math.min(MAX_NM, Math.max(1, Double.isNaN(nm) ? 1 : nm));
            String url = URL + Fmt.fixed(area.lat(), 4) + "/" + Fmt.fixed(area.lon(), 4) + "/" + miles;
            Object ac = Feeds.getObject(http, url, null).get("ac");
            if (ac instanceof List<?> list) {
                for (Object o : list) {
                    Map<String, Object> aircraft = Feeds.asMap(o);
                    CotEvent ev = aircraft == null ? null : toEvent(aircraft);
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

    /** One aircraft record to an event, or null if it has no usable position or hex. */
    CotEvent toEvent(Map<String, Object> ac) {
        Double lat = Json.num(ac.get("lat"));
        Double lon = Json.num(ac.get("lon"));
        Object hexObj = ac.get("hex");
        if (lat == null || lon == null || !Feeds.truthy(hexObj)) {
            return null; // the Python tool would also accept numeric strings; the API never sends them
        }
        String icao = Feeds.pyStr(hexObj);
        Object altFt = ac.get("alt_geom");
        if (altFt == null && ac.get("alt_baro") instanceof Number) {
            altFt = ac.get("alt_baro");
        }
        double hae = altFt instanceof Number n ? n.doubleValue() * Geo.FT_TO_M : CotEvent.UNKNOWN;

        String callsign = ac.get("flight") instanceof String f ? f.strip() : "";
        if (callsign.isEmpty()) {
            callsign = Feeds.truthy(ac.get("r")) ? Feeds.pyStr(ac.get("r")) : icao.toUpperCase();
        }
        List<String> parts = new ArrayList<>();
        parts.add("ICAO " + icao.toUpperCase());
        String[][] labelled = {{"reg", "r"}, {"type", "t"}, {"squawk", "squawk"}};
        for (String[] kv : labelled) {
            if (Feeds.truthy(ac.get(kv[1]))) {
                parts.add(kv[0] + " " + Feeds.pyStr(ac.get(kv[1])));
            }
        }
        Object emergency = ac.get("emergency");
        if (emergency != null && !"none".equals(emergency)) {
            parts.add("EMERGENCY " + Feeds.pyStr(emergency));
        }
        if ("ground".equals(ac.get("alt_baro"))) {
            parts.add("on ground");
        }
        Double gs = Json.num(ac.get("gs"));
        try {
            return CotEvent.builder("exerciser-adsb-" + icao.toLowerCase(),
                            "A7".equals(ac.get("category")) ? "a-n-A-C-H" : "a-n-A-C-F", lat, lon)
                    .hae(hae)
                    .ce(50.0)
                    .callsign(callsign)
                    .remarks(String.join(", ", parts))
                    .course(Json.num(ac.get("track")))
                    .speedMs(gs == null ? null : gs * Geo.KNOTS_TO_MS)
                    .staleSeconds(options.staleSeconds())
                    .build();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}

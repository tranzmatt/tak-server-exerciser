package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Satellite fire hotspots from NASA FIRMS (free MAP_KEY), ported from the Python tool's {@code firms.py}. The key
 * is read from the {@link KeyLookup} at every fetch and travels in the URL path, so every message that can carry a
 * URL goes through {@link Secrets#redact} (the controller and the HTTP source both do that).
 */
public final class FirmsFeed implements Feed {
    public static final String KEY_NAME = "FIRMS_MAP_KEY";
    private static final String BASE = "https://firms.modaps.eosdis.nasa.gov/api/area/csv/";
    private static final List<String> SOURCES = List.of("VIIRS_SNPP_NRT", "VIIRS_NOAA20_NRT");
    private static final int DAYS = 1;
    private static final int MIN_CONFIDENCE = 1; // nominal
    private static final Pattern NUMBER = Pattern.compile("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?");

    private final HttpSource http;
    private final FeedOptions options;
    private final KeyLookup keys;

    public FirmsFeed(HttpSource http, FeedOptions options, KeyLookup keys) {
        this.http = http;
        this.options = options;
        this.keys = keys;
    }

    @Override
    public String name() {
        return "firms";
    }

    @Override
    public Duration defaultInterval() {
        return options.interval();
    }

    @Override
    public String description() {
        return "Satellite fire hotspots (NASA FIRMS VIIRS/MODIS)";
    }

    @Override
    public Optional<String> blocker() {
        return keys.get(KEY_NAME).isPresent() ? Optional.empty() : Optional.of("needs a FIRMS key");
    }

    private record Ranked(double frp, CotEvent event) {}

    @Override
    public List<CotEvent> fetch(List<Area> areas) throws Exception {
        String key = keys.get(KEY_NAME).orElseThrow(() -> new IOException("needs a FIRMS key"));
        Map<String, Ranked> events = new LinkedHashMap<>();
        int ok = 0;
        Exception last = null;
        for (Area area : areas) {
            double[] b = Geo.bbox(area.lat(), area.lon(), area.radiusKm());
            for (String source : SOURCES) {
                String url = BASE + key + "/" + source + "/" + Fmt.fixed(b[0], 4) + "," + Fmt.fixed(b[1], 4) + ","
                        + Fmt.fixed(b[2], 4) + "," + Fmt.fixed(b[3], 4) + "/" + DAYS;
                List<Map<String, String>> rows;
                try {
                    rows = rows(http.get(url, Map.of()));
                } catch (IOException e) {
                    last = e;
                    continue;
                }
                ok++;
                for (Map<String, String> row : rows) {
                    Ranked r = toEvent(row, source);
                    if (r != null) {
                        events.put(r.event().uid(), r);
                    }
                }
            }
        }
        if (ok == 0 && last != null) {
            throw last;
        }
        List<Ranked> ranked = new ArrayList<>(events.values());
        ranked.sort((x, y) -> Double.compare(y.frp(), x.frp())); // strongest fires first; the sort is stable
        List<CotEvent> out = new ArrayList<>();
        for (Ranked r : ranked) {
            if (out.size() >= options.maxEntities()) {
                break;
            }
            out.add(r.event());
        }
        return out;
    }

    private static List<Map<String, String>> rows(String text) throws IOException {
        if (!text.stripLeading().toLowerCase(Locale.ROOT).startsWith("latitude")) {
            String start = text.strip();
            throw new IOException("FIRMS returned no data: '" + (start.length() > 120 ? start.substring(0, 120) : start) + "'");
        }
        List<List<String>> table = Csv.parse(text);
        List<Map<String, String>> out = new ArrayList<>();
        if (table.isEmpty()) {
            return out;
        }
        List<String> header = table.get(0);
        for (List<String> fields : table.subList(1, table.size())) {
            Map<String, String> row = new LinkedHashMap<>();
            for (int i = 0; i < header.size(); i++) {
                row.put(header.get(i), i < fields.size() ? fields.get(i) : null);
            }
            out.add(row);
        }
        return out;
    }

    /** VIIRS gives l/n/h, MODIS gives 0-100. */
    static int confidenceRank(String value) {
        String v = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        switch (v) {
            case "l", "low":
                return 0;
            case "n", "nominal":
                return 1;
            case "h", "high":
                return 2;
            default:
                break;
        }
        Double pct = number(v);
        if (pct == null) {
            return 1;
        }
        return pct >= 80 ? 2 : pct >= 30 ? 1 : 0;
    }

    /** A decimal number as Python's {@code float()} reads it (no Java suffixes such as 1.5d), or null. */
    private static Double number(String s) {
        if (s == null) {
            return null;
        }
        String t = s.strip();
        if (!NUMBER.matcher(t).matches()) {
            return null;
        }
        try {
            return Double.parseDouble(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean has(String s) {
        return s != null && !s.isEmpty();
    }

    private Ranked toEvent(Map<String, String> row, String source) {
        Double lat = number(row.get("latitude"));
        Double lon = number(row.get("longitude"));
        Double frp = has(row.get("frp")) ? number(row.get("frp")) : Double.valueOf(0);
        if (lat == null || lon == null || frp == null) {
            return null;
        }
        String conf = row.get("confidence") == null ? "" : row.get("confidence");
        if (confidenceRank(conf) < MIN_CONFIDENCE) {
            return null;
        }
        String date = row.containsKey("acq_date") ? nullToEmpty(row.get("acq_date")) : "?";
        String time = zfill4(nullToEmpty(row.get("acq_time")));
        String when = date + " " + time.substring(0, 2) + ":" + time.substring(2) + " UTC";
        String brightRaw = has(row.get("bright_ti4")) ? row.get("bright_ti4") : has(row.get("brightness")) ? row.get("brightness") : "";
        String satellite = row.containsKey("satellite") ? nullToEmpty(row.get("satellite")) : source;
        List<String> parts = new ArrayList<>();
        parts.add("FRP " + Fmt.fixed(frp, 1) + " MW");
        parts.add("confidence " + conf);
        parts.add(has(satellite) ? satellite : source);
        parts.add(when);
        parts.add(switch (nullToEmpty(row.get("daynight"))) {
            case "D" -> "day";
            case "N" -> "night";
            default -> "";
        });
        if (!brightRaw.isEmpty()) {
            Double bright = number(brightRaw);
            if (bright == null) {
                return null; // the Python tool would stop the whole poll here; one bad row should not
            }
            parts.add(2, Fmt.fixed(bright, 0) + " K");
        }
        parts.removeIf(String::isEmpty);
        String uid = "exerciser-firms-" + Fmt.fixed(lat, 4) + "_" + Fmt.fixed(lon, 4) + "_" + nullToEmpty(row.get("acq_date")) + "_"
                + nullToEmpty(row.get("acq_time")) + "_" + satellite;
        try {
            CotEvent ev = CotEvent.builder(uid, "b-m-p-s-m", lat, lon)
                    .how("m-g")
                    .color(frp >= 50 ? Geo.RED : Geo.ORANGE)
                    .callsign("Fire hotspot " + Fmt.fixed(frp, 0) + " MW")
                    .remarks(String.join(" | ", parts))
                    .staleSeconds(options.staleSeconds())
                    .build();
            return new Ranked(frp, ev);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String zfill4(String s) {
        return s.length() >= 4 ? s : "0".repeat(4 - s.length()) + s;
    }
}

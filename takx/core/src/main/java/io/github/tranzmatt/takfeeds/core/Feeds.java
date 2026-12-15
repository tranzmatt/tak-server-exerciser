package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Registry of the feeds this build implements, plus small helpers the feeds share. */
public final class Feeds {
    /** Identifies this tool to the public data services it polls. */
    public static final String USER_AGENT = "tak-feeds-takx/0.1 (+https://github.com/tranzmatt/tak-server-exerciser)";

    private static final List<String> NAMES = List.of("adsb", "eonet");

    private Feeds() {}

    public static List<String> names() {
        return NAMES;
    }

    public static Feed create(String name, HttpSource http, FeedOptions options) {
        return switch (name) {
            case "adsb" -> new AdsbFeed(http, options);
            case "eonet" -> new EonetFeed(http, options);
            default -> throw new IllegalArgumentException("unknown feed: " + name);
        };
    }

    /** GETs a URL and parses the body as a JSON object. */
    static Map<String, Object> getObject(HttpSource http, String url, Map<String, String> params) throws IOException {
        String body = http.get(url, params);
        Object parsed;
        try {
            parsed = Json.parse(body);
        } catch (IllegalArgumentException e) {
            throw new IOException("GET " + url + " returned invalid JSON: " + e.getMessage(), e);
        }
        Map<String, Object> map = asMap(parsed);
        if (map == null) {
            throw new IOException("GET " + url + " returned JSON that is not an object");
        }
        return map;
    }

    /** The value as a JSON object, or null if it is not one. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> ? (Map<String, Object>) o : null;
    }

    /** Python truthiness: null, false, 0 and "" are false. */
    static boolean truthy(Object o) {
        if (o == null) {
            return false;
        }
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof Number n) {
            return n.doubleValue() != 0;
        }
        if (o instanceof String s) {
            return !s.isEmpty();
        }
        return true;
    }

    /** Python {@code str()} of a JSON value, for the scalar types the feeds put into text. */
    static String pyStr(Object o) {
        if (o instanceof Double d) {
            return Fmt.pyRepr(d);
        }
        return String.valueOf(o);
    }
}

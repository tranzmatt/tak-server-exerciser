package io.github.tranzmatt.takfeeds.core;

import java.time.Duration;
import java.util.Map;

/** Per-feed tuning: how often to poll, how long a position stays on the map, and a cap on events per poll. */
public record FeedOptions(Duration interval, double staleSeconds, int maxEntities) {
    private static final Map<String, FeedOptions> DEFAULTS = Map.of(
            "adsb", new FeedOptions(Duration.ofSeconds(15), 60, 500),
            "nws", new FeedOptions(Duration.ofSeconds(300), 1800, 500),
            "nws_obs", new FeedOptions(Duration.ofSeconds(600), 3600, 500),
            "usgs", new FeedOptions(Duration.ofSeconds(300), 3600, 500),
            "eonet", new FeedOptions(Duration.ofSeconds(900), 21600, 500),
            "traffic", new FeedOptions(Duration.ofSeconds(300), 900, 500),
            "firms", new FeedOptions(Duration.ofSeconds(1800), 10800, 500),
            // a stream: the interval is unused, the stale time is how long a ship stays on the map after its last report
            "ais", new FeedOptions(Duration.ofSeconds(60), 900, 500));

    /** The defaults the Python tool uses for this feed. */
    public static FeedOptions defaultsFor(String feedName) {
        FeedOptions o = DEFAULTS.get(feedName);
        if (o == null) {
            throw new IllegalArgumentException("unknown feed: " + feedName);
        }
        return o;
    }
}

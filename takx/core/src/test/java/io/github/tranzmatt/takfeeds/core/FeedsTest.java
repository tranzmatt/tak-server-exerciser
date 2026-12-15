package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class FeedsTest {
    @Test
    void namesListsTheImplementedFeeds() {
        assertEquals(List.of("adsb", "eonet"), Feeds.names());
    }

    @Test
    void defaultsMatchThePythonTool() {
        assertEquals(new FeedOptions(Duration.ofSeconds(15), 60, 500), FeedOptions.defaultsFor("adsb"));
        assertEquals(new FeedOptions(Duration.ofSeconds(900), 21600, 500), FeedOptions.defaultsFor("eonet"));
        assertThrows(IllegalArgumentException.class, () -> FeedOptions.defaultsFor("nope"));
    }

    @Test
    void createBuildsTheNamedFeed() {
        HttpSource none = (url, params) -> "{}";
        Feed adsb = Feeds.create("adsb", none, FeedOptions.defaultsFor("adsb"));
        assertInstanceOf(AdsbFeed.class, adsb);
        assertEquals("adsb", adsb.name());
        assertEquals(Duration.ofSeconds(15), adsb.defaultInterval());
        assertEquals("eonet", Feeds.create("eonet", none, FeedOptions.defaultsFor("eonet")).name());
        assertThrows(IllegalArgumentException.class, () -> Feeds.create("nope", none, FeedOptions.defaultsFor("adsb")));
    }
}

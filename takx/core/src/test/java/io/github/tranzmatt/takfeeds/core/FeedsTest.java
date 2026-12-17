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
        assertEquals(List.of("adsb", "usgs", "nws", "nws_obs", "eonet", "traffic", "firms", "ais"), Feeds.names());
    }

    @Test
    void defaultsMatchThePythonTool() {
        assertEquals(new FeedOptions(Duration.ofSeconds(15), 60, 500), FeedOptions.defaultsFor("adsb"));
        assertEquals(new FeedOptions(Duration.ofSeconds(900), 21600, 500), FeedOptions.defaultsFor("eonet"));
        assertEquals(new FeedOptions(Duration.ofSeconds(300), 900, 500), FeedOptions.defaultsFor("traffic"));
        assertEquals(new FeedOptions(Duration.ofSeconds(1800), 10800, 500), FeedOptions.defaultsFor("firms"));
        assertEquals(new FeedOptions(Duration.ofSeconds(60), 900, 500), FeedOptions.defaultsFor("ais"));
        assertEquals(new FeedOptions(Duration.ofSeconds(300), 1800, 500), FeedOptions.defaultsFor("nws"));
        assertEquals(new FeedOptions(Duration.ofSeconds(600), 3600, 500), FeedOptions.defaultsFor("nws_obs"));
        assertEquals(new FeedOptions(Duration.ofSeconds(300), 3600, 500), FeedOptions.defaultsFor("usgs"));
        assertThrows(IllegalArgumentException.class, () -> FeedOptions.defaultsFor("nope"));
    }

    @Test
    void createBuildsTheAisStreamFeedOverTheGivenConnector() {
        HttpSource none = (url, params) -> "{}";
        WebSocketConnector sockets = (url, timeout) -> {
            throw new java.io.IOException("offline");
        };
        Feed without = Feeds.create("ais", none, sockets, FeedOptions.defaultsFor("ais"), key -> java.util.Optional.empty());
        assertInstanceOf(AisFeed.class, without);
        assertInstanceOf(StreamFeed.class, without);
        assertEquals(true, without.blocker().isPresent());
        Feed with = Feeds.create("ais", none, sockets, FeedOptions.defaultsFor("ais"), key -> java.util.Optional.of("test-key-123456"));
        assertEquals(true, with.blocker().isEmpty());
        assertInstanceOf(AisFeed.class, Feeds.create("ais", none, FeedOptions.defaultsFor("ais"), key -> java.util.Optional.empty()));
        assertInstanceOf(AdsbFeed.class, Feeds.create("adsb", none, sockets, FeedOptions.defaultsFor("adsb"), key -> java.util.Optional.empty()));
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

    @Test
    void createBuildsKeyedFeedsWithTheLookup() {
        HttpSource none = (url, params) -> "{}";
        for (String name : List.of("traffic", "firms")) {
            Feed without = Feeds.create(name, none, FeedOptions.defaultsFor(name), key -> java.util.Optional.empty());
            assertEquals(name, without.name());
            assertEquals(true, without.blocker().isPresent(), name + " says what it is missing");
            Feed with = Feeds.create(name, none, FeedOptions.defaultsFor(name), key -> java.util.Optional.of("test-key-123456"));
            assertEquals(true, with.blocker().isEmpty(), name + " can run when its key is found");
        }
        assertInstanceOf(TrafficFeed.class, Feeds.create("traffic", none, FeedOptions.defaultsFor("traffic"), key -> java.util.Optional.empty()));
        assertInstanceOf(FirmsFeed.class, Feeds.create("firms", none, FeedOptions.defaultsFor("firms"), key -> java.util.Optional.empty()));
    }

    @Test
    void theThreeArgumentCreateFindsNoKeysSoKeyedFeedsAreBlocked() {
        HttpSource none = (url, params) -> "{}";
        assertEquals(true, Feeds.create("traffic", none, FeedOptions.defaultsFor("traffic")).blocker().isPresent());
        assertEquals(true, Feeds.create("adsb", none, FeedOptions.defaultsFor("adsb")).blocker().isEmpty());
    }

    @Test
    void requiredKeyMapsTrafficAndFiresAndNothingElse() {
        assertEquals("TOMTOM_API_KEY", Feeds.requiredKey("traffic"));
        assertEquals("FIRMS_MAP_KEY", Feeds.requiredKey("firms"));
        assertEquals("AISSTREAM_API_KEY", Feeds.requiredKey("ais"));
        assertEquals(null, Feeds.requiredKey("adsb"));
        assertEquals(null, Feeds.requiredKey("eonet"));
        assertEquals(null, Feeds.requiredKey("nws"));
        assertInstanceOf(NwsFeed.class, Feeds.create("nws", (url, params) -> "{}", FeedOptions.defaultsFor("nws")));
        assertThrows(IllegalArgumentException.class, () -> Feeds.requiredKey("nope"));
    }

    @Test
    void everyRequiredKeyIsAKnownKeyName() {
        for (String name : Feeds.names()) {
            String key = Feeds.requiredKey(name);
            if (key != null) {
                assertEquals(true, KeyNames.ALL.contains(key), key);
            }
        }
    }
}

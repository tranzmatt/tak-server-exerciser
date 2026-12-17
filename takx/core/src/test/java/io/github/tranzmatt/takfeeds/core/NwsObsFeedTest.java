package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class NwsObsFeedTest {
    private static final Instant WEATHER_NOW = Instant.parse("2026-12-14T23:00:00Z");
    private static final Area AREA = new Area("t", 27.9506, -82.4572, 60);
    private static final Map<?, ?> FIXTURE = (Map<?, ?>) Json.parse(GoldenSupport.fixture("obs_stations.json"));
    private static final String OBS = GoldenSupport.fixture("obs.json");

    private static String normal(String url) {
        if (url.contains("/observations/latest")) {
            return OBS;
        }
        return Json.write(FIXTURE.get(url.contains("/points/") ? "points" : "stations"));
    }

    private static NwsObsFeed feed(HttpSource http, Instant now) {
        return new NwsObsFeed(http, FeedOptions.defaultsFor("nws_obs"), () -> now);
    }

    private static NwsObsFeed feed(HttpSource http) {
        return feed(http, WEATHER_NOW);
    }

    private static List<String> xml(List<CotEvent> events) {
        return events.stream().map(e -> GoldenSupport.oneLine(e.toXml(GoldenSupport.NOW))).toList();
    }

    private static String station(String id, String coordinates) {
        return "{\"properties\":{\"stationIdentifier\":\"" + id + "\",\"name\":\"n\"},\"geometry\":{\"coordinates\":" + coordinates + "}}";
    }

    private static RoutedHttp withStations(List<String> stations) {
        String body = "{\"features\":[" + String.join(",", stations) + "]}";
        return new RoutedHttp((url, p) -> url.contains("/gridpoints/") ? body : normal(url));
    }

    private static RoutedHttp failing(String urlPart, IOException failure) {
        return new RoutedHttp((url, p) -> {
            if (url.contains(urlPart)) {
                throw failure;
            }
            return normal(url);
        });
    }

    @Test
    void eventsAndRequestsMatchThePythonGolden() throws Exception {
        RoutedHttp http = new RoutedHttp((url, p) -> normal(url));
        assertEquals(GoldenSupport.goldenLines("nws_obs.xml"), xml(feed(http).fetch(List.of(AREA))));
        assertEquals(GoldenSupport.goldenLines("nws_obs.requests.txt"), http.requests);
    }

    @Test
    void theStationListIsFetchedOncePerArea() throws Exception {
        RoutedHttp http = new RoutedHttp((url, p) -> normal(url));
        NwsObsFeed feed = feed(http);
        feed.fetch(List.of(AREA));
        feed.fetch(List.of(AREA));
        assertEquals(1, http.count("/points/"));
        assertEquals(1, http.count("/gridpoints/"));
    }

    @Test
    void reportsOlderThanThreeHoursAreDropped() throws Exception {
        Instant later = Instant.parse("2026-12-15T01:55:01Z");
        assertEquals(0, feed(new RoutedHttp((url, p) -> normal(url)), later).fetch(List.of(AREA)).size());
        assertEquals(2, feed(new RoutedHttp((url, p) -> normal(url)), later.minusSeconds(1)).fetch(List.of(AREA)).size());
    }

    @Test
    void keepsAtMostFifteenStationsNearestFirst() throws Exception {
        List<String> stations = new ArrayList<>();
        for (int i = 19; i >= 0; i--) {
            stations.add(station("K" + (100 + i), "[-82.4572," + (27.9506 + i * 0.01) + "]"));
        }
        List<CotEvent> events = feed(withStations(stations)).fetch(List.of(AREA));
        assertEquals(15, events.size());
        assertEquals("exerciser-obs-K100", events.get(0).uid());
        assertEquals("exerciser-obs-K114", events.get(14).uid());
    }

    @Test
    void noStationsInTheRadiusIsAnEmptyResult() throws Exception {
        assertEquals(0, feed(withStations(List.of(station("KFAR", "[-100,40]")))).fetch(List.of(AREA)).size());
    }

    @Test
    void everyStationLookupFailingThrows() {
        for (String part : List.of("/points/", "/observations/latest")) {
            assertThrows(IOException.class, () -> feed(failing(part, new IOException("HTTP 404"))).fetch(List.of(AREA)), part);
        }
    }

    @Test
    void oneStationFailingKeepsTheOthers() throws Exception {
        assertEquals(1, feed(failing("KNEAR", new IOException("HTTP 500"))).fetch(List.of(AREA)).size());
    }

    @Test
    void aStationWithBadCoordinatesIsSkipped() throws Exception {
        RoutedHttp http = withStations(List.of(station("KBAD", "[\"x\",\"y\"]"), station("KWILD", "[-82.4,99]"),
                station("KSHORT", "[1]"), "7", station("K WS", "[-82.4572,27.9506]"), station("KOK", "[-82.46,27.96]")));
        List<String> ids = feed(http).fetch(List.of(AREA)).stream().map(CotEvent::uid).toList();
        assertTrue(ids.contains("exerciser-obs-KOK"), ids.toString());
        assertTrue(!ids.contains("exerciser-obs-KBAD") && !ids.contains("exerciser-obs-KWILD"), ids.toString());
    }

    @Test
    void nullValuesAreLeftOut() throws Exception {
        String empty = "{\"properties\":{\"timestamp\":\"2026-12-14T22:55:00+00:00\",\"textDescription\":null,"
                + "\"temperature\":{\"value\":null},\"windSpeed\":null,\"windDirection\":{\"value\":null},"
                + "\"barometricPressure\":{},\"elevation\":{\"value\":null}}}";
        RoutedHttp http = new RoutedHttp((url, p) -> url.contains("/observations/") ? empty : normal(url));
        String line = xml(feed(http).fetch(List.of(AREA))).get(0);
        assertTrue(line.contains("callsign=\"KALSO\""), line);
        assertTrue(line.contains("hae=\"9999999.0\""), line);
        assertTrue(line.contains("<remarks>Also Near @ 22:55Z</remarks>"), line);
    }

    @Test
    void rateLimitEndsThePoll() {
        for (String part : List.of("/points/", "/gridpoints/", "/observations/")) {
            assertThrows(RateLimitedException.class,
                    () -> feed(failing(part, new RateLimitedException("429", null))).fetch(List.of(AREA)), part);
        }
    }

    @Test
    void anInterruptedPollMakesNoFurtherRequests() {
        RoutedHttp http = new RoutedHttp((url, p) -> {
            Thread.currentThread().interrupt();
            return normal(url);
        });
        try {
            assertThrows(IOException.class, () -> feed(http).fetch(List.of(AREA)));
            assertEquals(1, http.requests.size());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void compassMatchesPython() {
        assertEquals("N", NwsObsFeed.compass(0));
        assertEquals("S", NwsObsFeed.compass(180));
        assertEquals("N", NwsObsFeed.compass(348.75));
        assertEquals("NNW", NwsObsFeed.compass(-22.5));
    }
}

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

class NwsFeedTest {
    /** Must equal WEATHER_NOW in takx/tools/gen_golden_feeds.py. */
    private static final Instant WEATHER_NOW = Instant.parse("2026-12-14T23:00:00Z");
    private static final Area AREA = new Area("t", 27.9506, -82.4572, 60);
    private static final Map<?, ?> FIXTURE = (Map<?, ?>) Json.parse(GoldenSupport.fixture("nws_zones.json"));

    private static String alerts() {
        return Json.write(FIXTURE.get("alerts"));
    }

    private static String zone(String url) {
        String id = url.substring(url.lastIndexOf('/') + 1);
        return Json.write(((Map<?, ?>) FIXTURE.get("zones")).get(id));
    }

    private static String normal(String url) {
        return url.contains("alerts/active") ? alerts() : zone(url);
    }

    private static NwsFeed feed(HttpSource http) {
        return new NwsFeed(http, FeedOptions.defaultsFor("nws"), () -> WEATHER_NOW);
    }

    private static List<String> xml(List<CotEvent> events) {
        return events.stream().map(e -> GoldenSupport.oneLine(e.toXml(GoldenSupport.NOW))).toList();
    }

    private static long shapes(List<CotEvent> events) {
        return xml(events).stream().filter(x -> x.contains("type=\"u-d-f\"")).count();
    }

    @Test
    void eventsAndRequestsMatchThePythonGolden() throws Exception {
        RoutedHttp http = new RoutedHttp((url, p) -> normal(url));
        assertEquals(GoldenSupport.goldenLines("nws.xml"), xml(feed(http).fetch(List.of(AREA))));
        assertEquals(GoldenSupport.goldenLines("nws.requests.txt"), http.requests);
    }

    @Test
    void zonesAreFetchedOncePerProcess() throws Exception {
        RoutedHttp http = new RoutedHttp((url, p) -> normal(url));
        NwsFeed feed = feed(http);
        feed.fetch(List.of(AREA));
        feed.fetch(List.of(AREA));
        assertEquals(1, http.count("FLZ001"));
        assertEquals(16, http.count("alerts/active")); // 7 points and the national list, twice
    }

    @Test
    void aFailedZoneIsRetriedNextPoll() throws Exception {
        boolean[] down = {true};
        RoutedHttp http = new RoutedHttp((url, p) -> {
            if (down[0] && url.endsWith("FLZ001")) {
                throw new IOException("HTTP 503");
            }
            return normal(url);
        });
        NwsFeed feed = feed(http);
        long before = shapes(feed.fetch(List.of(AREA)));
        down[0] = false;
        assertEquals(before + 1, shapes(feed.fetch(List.of(AREA))));
        assertEquals(2, http.count("FLZ001"));
    }

    @Test
    void oneFailedSamplePointDoesNotLoseTheRest() throws Exception {
        boolean[] first = {true};
        RoutedHttp http = new RoutedHttp((url, p) -> {
            if (first[0]) {
                first[0] = false;
                throw new IOException("boom");
            }
            return normal(url);
        });
        assertEquals(GoldenSupport.goldenLines("nws.xml"), xml(feed(http).fetch(List.of(AREA))));
    }

    @Test
    void allSamplePointsFailingThrows() {
        RoutedHttp http = new RoutedHttp((url, p) -> {
            throw new IOException("offline");
        });
        assertThrows(IOException.class, () -> feed(http).fetch(List.of(AREA)));
    }

    @Test
    void rateLimitEndsThePoll() {
        for (String limited : List.of("alerts/active", "FLZ001")) {
            RoutedHttp http = new RoutedHttp((url, p) -> {
                if (url.contains(limited)) {
                    throw new RateLimitedException("429", null);
                }
                return normal(url);
            });
            assertThrows(RateLimitedException.class, () -> feed(http).fetch(List.of(AREA)), limited);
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
    void brokenRingsAndInvalidZoneJsonAreSkipped() throws Exception {
        String good = "[[-82.6,27.7],[-82.2,27.7],[-82.2,28.1],[-82.6,28.1]]";
        for (String bad : List.of("{not json",
                "{\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[[\"x\",\"y\"],[1,2]]]}}",
                "{\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[[-82,99],[-81,99],[-81,100]]]}}",
                "{\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[]]}}",
                "{\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[7]}}")) {
            RoutedHttp http = new RoutedHttp((url, p) -> url.contains("alerts/active") ? alerts()
                    : url.endsWith("FLZ001") ? "{\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[" + good + "]}}" : bad);
            List<CotEvent> events = feed(http).fetch(List.of(AREA));
            assertEquals(2, shapes(events), bad); // FLZ001 and the alert with its own polygon
        }
    }

    @Test
    void nullPropertiesReadSensibly() throws Exception {
        for (String expires : List.of("null", "\"not a date\"")) {
            String body = "{\"features\":[{\"id\":\"a\",\"geometry\":null,\"properties\":{\"event\":null,\"severity\":null,"
                    + "\"urgency\":null,\"headline\":null,\"areaDesc\":null,\"affectedZones\":null,\"expires\":" + expires + "}}]}";
            List<String> lines = xml(feed(new RoutedHttp((url, p) -> body)).fetch(List.of(AREA)));
            assertEquals(1, lines.size());
            String line = lines.get(0);
            assertTrue(line.contains("callsign=\"Weather alert\""), line);
            assertTrue(line.contains("<remarks>severity ?, urgency ?</remarks>"), line);
            assertTrue(line.contains("stale=\"2026-01-01T00:30:00.123Z\""), line);
        }
    }

    @Test
    void staleLastsUntilTheLaterOfExpiryAndEnd() throws Exception {
        String past = "\"2026-12-14T12:00:00Z\"";
        String soon = "\"2026-12-15T00:00:00Z\""; // an hour after WEATHER_NOW
        String later = "\"2026-12-15T01:00:00Z\"";
        String[][] cases = {
            {past, later, "02:00"}, {later, soon, "02:00"}, {"null", soon, "01:00"}, {"\"not a date\"", soon, "01:00"},
            {past, "null", "00:30"}, {past, past, "00:30"}};
        for (String[] c : cases) {
            String body = "{\"features\":[{\"id\":\"a\",\"properties\":{\"expires\":" + c[0] + ",\"ends\":" + c[1] + "}}]}";
            String line = xml(feed(new RoutedHttp((url, p) -> body)).fetch(List.of(AREA))).get(0);
            assertTrue(line.contains("stale=\"2026-01-01T" + c[2] + ":00.123Z\""), c[0] + " " + c[1] + ": " + line);
        }
    }

    /** TAKX fills a shape only when its last point repeats the first; otherwise it draws an open line. */
    @Test
    void everyShapeIsAClosedRing() throws Exception {
        for (String line : xml(feed(new RoutedHttp((url, p) -> normal(url))).fetch(List.of(AREA)))) {
            if (line.contains("type=\"u-d-f\"")) {
                List<String> points = java.util.regex.Pattern.compile("<link point=\"([^\"]+)\"").matcher(line)
                        .results().map(m -> m.group(1)).toList();
                assertTrue(points.size() > 3 && points.size() <= 41, line);
                assertEquals(points.get(0), points.get(points.size() - 1), line);
            }
        }
    }

    private static String square(double lat, double lon, double d) {
        return "[[" + (lon - d) + "," + (lat - d) + "],[" + (lon + d) + "," + (lat - d) + "],[" + (lon + d) + "," + (lat + d)
                + "],[" + (lon - d) + "," + (lat + d) + "]]";
    }

    @Test
    void eachZoneGetsItsLargestPieceBeforeAnySmallOne() throws Exception {
        StringBuilder islands = new StringBuilder();
        for (int i = 0; i < 7; i++) {
            islands.append('[').append(square(27.95 + i * 0.01, -82.45, 0.02)).append("],"); // nearer than any other zone
        }
        Map<String, String> zones = Map.of(
                "FLZ001", "{\"geometry\":{\"type\":\"MultiPolygon\",\"coordinates\":[" + islands + "[" + square(27.9, -82.1, 0.2) + "]]}}",
                "FLZ002", "{\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[" + square(28.3, -82.2, 0.1) + "]}}",
                "FLZ003", "{\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[" + square(28.4, -82.45, 0.2) + "]}}");
        List<String> shapes = xml(feed(new RoutedHttp((url, p) -> url.contains("alerts/active") ? alerts()
                : zones.getOrDefault(url.substring(url.lastIndexOf('/') + 1), "{}"))).fetch(List.of(AREA)))
                .stream().filter(x -> x.contains("uid=\"exerciser-nws-ecc4a80e77d27ea9-s")).toList();
        assertEquals(6, shapes.size()); // islands fill what is left
        List<String> centres = shapes.subList(0, 3).stream()
                .map(x -> x.replaceAll(".*<point lat=\"([0-9.]{4}).*?lon=\"(-[0-9.]{5}).*", "$1 $2")).sorted().toList();
        assertEquals(List.of("27.9 -82.10", "28.3 -82.20", "28.4 -82.45"), centres);
    }

    @Test
    void nameSaysUntilWhenAndDetailsAreOnSeparateLines() throws Exception {
        String[][] cases = { // expires, ends, what the name adds
            {"\"2026-12-15T00:00:00Z\"", "\"2026-12-16T19:00:00-05:00\"", " until Wed 7 PM"},
            {"\"2026-12-14T19:00:00-05:00\"", "null", " until Mon 7 PM"},
            {"null", "\"2026-12-15T00:30:00-05:00\"", " until Tue 12:30 AM"},
            {"\"2026-12-14T12:00:00Z\"", "null", ""}};
        for (String[] c : cases) {
            String body = "{\"features\":[{\"id\":\"a\",\"properties\":{\"event\":\"Flood Watch\",\"severity\":\"Severe\","
                    + "\"urgency\":\"Expected\",\"headline\":\"H\",\"areaDesc\":\"A\",\"expires\":" + c[0] + ",\"ends\":" + c[1] + "}}]}";
            String line = xml(feed(new RoutedHttp((url, p) -> body)).fetch(List.of(AREA))).get(0);
            assertTrue(line.contains("callsign=\"Flood Watch" + c[2] + "\""), line);
            String until = c[2].isEmpty() ? "" : "," + c[2];
            assertTrue(line.contains("<remarks>severity Severe, urgency Expected" + until + "\\nH\\nA</remarks>"), line);
        }
    }

    @Test
    void stopsAtTheEventCap() throws Exception {
        NwsFeed feed = new NwsFeed(new RoutedHttp((url, p) -> normal(url)),
                new FeedOptions(java.time.Duration.ofSeconds(300), 1800, 2), () -> WEATHER_NOW);
        assertEquals(2, new ArrayList<>(feed.fetch(List.of(AREA))).size());
    }

    /** An alert carrying its own outline: a small square centred on (lat, lon), covering no sample point. */
    private static String flood(String id, double lat, double lon) {
        double d = 0.03;
        return "{\"id\":\"" + id + "\",\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[["
                + (lon - d) + "," + (lat - d) + "],[" + (lon + d) + "," + (lat - d) + "],[" + (lon + d) + "," + (lat + d)
                + "],[" + (lon - d) + "," + (lat + d) + "],[" + (lon - d) + "," + (lat - d) + "]]]},"
                + "\"properties\":{\"id\":\"" + id + "\",\"event\":\"Flood Warning\",\"severity\":\"Severe\"}}";
    }

    private static String list(String... features) {
        return "{\"features\":[" + String.join(",", features) + "]}";
    }

    @Test
    void anAlertOutlinedBetweenTheSamplePointsIsFoundInTheNationalList() throws Exception {
        RoutedHttp http = new RoutedHttp((url, p) -> p.containsKey("point") ? list()
                : list(flood("near", 28.15, -82.55), flood("far", 45, -100)));
        List<String> events = xml(feed(http).fetch(List.of(AREA)));
        assertEquals(2, events.size(), "a marker and a shape for the near one only: " + events);
        assertTrue(events.get(0).contains("Flood Warning"));
        assertEquals(8, http.count("alerts/active"));
    }

    @Test
    void theNationalListFailingKeepsWhatThePointsFound() throws Exception {
        RoutedHttp http = new RoutedHttp((url, p) -> {
            if (url.contains("alerts/active") && !p.containsKey("point")) {
                throw new IOException("HTTP 503");
            }
            return normal(url);
        });
        assertEquals(GoldenSupport.goldenLines("nws.xml"), xml(feed(http).fetch(List.of(AREA))));
    }

    @Test
    void whereNoPointAnswersTheErrorIsStillReported() {
        RoutedHttp http = new RoutedHttp((url, p) -> {
            if (p.containsKey("point")) {
                throw new IOException("HTTP 400"); // outside the US
            }
            return list();
        });
        assertThrows(IOException.class, () -> feed(http).fetch(List.of(AREA)));
    }
}

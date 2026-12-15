package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class TrafficFeedTest {
    /** Same placeholder the golden generator puts in the environment (tools/gen_golden_feeds.py). */
    static final String KEY = "golden-" + "tomtom-key";
    private static final KeyLookup HAS_KEY = name -> Optional.of(KEY);
    private static final KeyLookup NO_KEY = name -> Optional.empty();
    private static final Clock NOW = Clock.fixed(GoldenSupport.NOW, ZoneOffset.UTC);

    private static TrafficFeed feed(HttpSource http) {
        return new TrafficFeed(http, FeedOptions.defaultsFor("traffic"), HAS_KEY, NOW);
    }

    private static List<String> xml(List<CotEvent> events) {
        return events.stream().map(e -> GoldenSupport.oneLine(e.toXml(GoldenSupport.NOW))).toList();
    }

    private static String incidents(String... incident) {
        return "{\"incidents\":[" + String.join(",", incident) + "]}";
    }

    private static int spot;

    /** An incident at its own position (same-category incidents at one spot are merged, as in Python). */
    private static String point(String id, int category, int magnitude, String extra) {
        return pointAt(-82.4 - 0.05 * spot++, id, category, magnitude, extra);
    }

    private static String pointAt(double lon, String id, int category, int magnitude, String extra) {
        return "{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[" + lon + ",27.95]},\"properties\":{\"id\":\""
                + id + "\",\"iconCategory\":" + category + ",\"magnitudeOfDelay\":" + magnitude + extra + "}}";
    }

    @Test
    void eventsMatchPythonGolden() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("tomtom.json"));
        assertEquals(GoldenSupport.goldenLines("traffic.xml"), xml(feed(http).fetch(List.of(AdsbFeedTest.AREA))));
    }

    @Test
    void requestsMatchPythonGolden() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("tomtom.json"));
        feed(http).fetch(List.of(AdsbFeedTest.AREA));
        assertEquals(GoldenSupport.goldenLines("traffic.requests.txt"), http.requests);
    }

    @Test
    void theBlockerNamesTheMissingKeyAndClearsWhenItIsFound() {
        HttpSource none = (url, params) -> "";
        assertEquals(Optional.of("needs a TomTom key"), new TrafficFeed(none, FeedOptions.defaultsFor("traffic"), NO_KEY, NOW).blocker());
        assertEquals(Optional.empty(), feed(none).blocker());
    }

    @Test
    void theKeyIsReadAtEveryFetchSoALateKeyWorks() throws Exception {
        FakeHttp http = new FakeHttp(incidents());
        String[] current = {null};
        TrafficFeed f = new TrafficFeed(http, FeedOptions.defaultsFor("traffic"),
                name -> Optional.ofNullable(current[0]), NOW);
        assertTrue(f.blocker().isPresent());
        current[0] = KEY;
        assertTrue(f.blocker().isEmpty());
        f.fetch(List.of(AdsbFeedTest.AREA));
        assertTrue(http.requests.get(0).contains("key=" + KEY), http.requests.get(0));
    }

    @Test
    void anIncidentWithoutIdOrGeometryIsSkipped() throws Exception {
        String noId = "{\"geometry\":{\"type\":\"Point\",\"coordinates\":[-82.4,27.95]},\"properties\":{}}";
        String noGeometry = "{\"geometry\":null,\"properties\":{\"id\":\"x\"}}";
        String emptyCoords = "{\"geometry\":{\"type\":\"LineString\",\"coordinates\":[]},\"properties\":{\"id\":\"y\"}}";
        assertEquals(List.of(), feed(new FakeHttp(incidents(noId, noGeometry, emptyCoords))).fetch(List.of(AdsbFeedTest.AREA)));
    }

    @Test
    void anEmptyOrMissingIncidentsListGivesNoEventsAndNoError() throws Exception {
        assertEquals(List.of(), feed(new FakeHttp("{\"incidents\":[]}")).fetch(List.of(AdsbFeedTest.AREA)));
        assertEquals(List.of(), feed(new FakeHttp("{\"incidents\":null}")).fetch(List.of(AdsbFeedTest.AREA)));
        assertEquals(List.of(), feed(new FakeHttp("{}")).fetch(List.of(AdsbFeedTest.AREA)));
    }

    @Test
    void aCategoryTheTableDoesNotKnowBecomesAnAlertedIncident() throws Exception {
        List<String> out = xml(feed(new FakeHttp(incidents(point("odd", 99, 1, "")))).fetch(List.of(AdsbFeedTest.AREA)));
        assertEquals(1, out.size());
        assertTrue(out.get(0).contains("callsign=\"[ALERT]\""), out.get(0));
        assertTrue(out.get(0).contains("<remarks>Incident | severity minor</remarks>"), out.get(0));
        assertTrue(out.get(0).contains("<color argb=\"" + Geo.ORANGE + "\" />"), out.get(0));
    }

    @Test
    void aJamIsColouredByDelaySeverityAndOtherCategoriesByTheirTable() throws Exception {
        String body = incidents(point("j3", 6, 3, ""), point("j2", 6, 2, ""), point("j1", 6, 1, ""), point("j0", 6, 0, ""),
                point("c1", 1, 0, ""), point("c8", 8, 0, ""));
        Map<String, String> byId = new java.util.LinkedHashMap<>();
        for (CotEvent e : feed(new FakeHttp(body)).fetch(List.of(AdsbFeedTest.AREA))) {
            String x = e.toXml(GoldenSupport.NOW);
            byId.put(x.substring(x.indexOf("exerciser-traffic-") + 18, x.indexOf('"', x.indexOf("exerciser-traffic-"))), x);
        }
        assertTrue(byId.get("j3").contains("argb=\"" + Geo.RED + "\""));
        assertTrue(byId.get("j2").contains("argb=\"" + Geo.ORANGE + "\""));
        assertTrue(byId.get("j1").contains("argb=\"" + Geo.AMBER + "\""));
        assertTrue(byId.get("j0").contains("argb=\"" + Geo.AMBER + "\""));
        assertTrue(byId.get("c1").contains("argb=\"" + Geo.MAGENTA + "\""));
        assertTrue(byId.get("c8").contains("argb=\"" + Geo.RED + "\""));
    }

    @Test
    void oppositeDirectionsOfTheSameRoadworkAreMergedToTheSmallestUid() throws Exception {
        String a = pointAt(-82.4, "w2", 9, 0, ",\"from\":\"A St\",\"to\":\"B St\"");
        String b = pointAt(-82.4, "w1", 9, 0, ",\"from\":\"B St\",\"to\":\"A St\"");
        String other = pointAt(-82.4, "w3", 9, 0, ",\"from\":\"C St\",\"to\":\"D St\"");
        List<CotEvent> out = feed(new FakeHttp(incidents(a, b, other))).fetch(List.of(AdsbFeedTest.AREA));
        assertEquals(List.of("exerciser-traffic-w1", "exerciser-traffic-w3"), out.stream().map(CotEvent::uid).toList());
    }

    @Test
    void anEndTimeShortensStalenessButNeverBelowSixtySeconds() throws Exception {
        String soon = point("s", 1, 0, ",\"endTime\":\"2026-01-01T00:05:00Z\"");
        String past = point("p", 1, 0, ",\"endTime\":\"2025-12-31T23:00:00Z\"");
        String far = point("f", 1, 0, ",\"endTime\":\"2099-01-01T00:00:00Z\"");
        String bad = point("b", 1, 0, ",\"endTime\":\"not a time\"");
        Map<String, String> stale = new java.util.LinkedHashMap<>();
        for (CotEvent e : feed(new FakeHttp(incidents(soon, past, far, bad))).fetch(List.of(AdsbFeedTest.AREA))) {
            String x = e.toXml(GoldenSupport.NOW);
            String id = x.substring(x.indexOf("exerciser-traffic-") + 18, x.indexOf('"', x.indexOf("exerciser-traffic-")));
            int at = x.indexOf("stale=\"") + 7;
            stale.put(id, x.substring(at, x.indexOf('"', at)));
        }
        assertEquals("2026-01-01T00:05:00.000Z", stale.get("s"), "expires at the end time");
        assertEquals("2026-01-01T00:01:00.123Z", stale.get("p"), "never below 60 s");
        assertEquals("2026-01-01T00:15:00.123Z", stale.get("f"), "capped at the feed's own stale time");
        assertEquals("2026-01-01T00:15:00.123Z", stale.get("b"), "an unreadable end time is ignored");
    }

    @Test
    void delayMinutesRoundHalfToEvenLikePython() throws Exception {
        // 150 s = 2.5 min and 390 s = 6.5 min: Python's :.0f gives 2 and 6, a plain round would give 3 and 7
        String body = incidents(point("a", 6, 1, ",\"delay\":150"), point("b", 6, 1, ",\"delay\":390"),
                point("c", 6, 1, ",\"delay\":59"), point("d", 6, 1, ",\"delay\":60"));
        String all = String.join("\n", xml(feed(new FakeHttp(body)).fetch(List.of(AdsbFeedTest.AREA))));
        assertTrue(all.contains("callsign=\"[JAM]  +2min\""), all);
        assertTrue(all.contains("callsign=\"[JAM]  +6min\""), all);
        assertTrue(all.contains("callsign=\"[JAM]  +1min\""), all);
        assertEquals(3, all.split("\\+\\dmin", -1).length - 1, "59 s is below a minute and shows no delay");
    }

    @Test
    void theKeyNeverAppearsInAnErrorMessage() {
        // the key goes through a real KeyResolver, which is what registers it for masking in the plugin
        Settings settings = new Settings();
        settings.setKeysFile(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "tak-feeds-no-such-keys-file").toString());
        KeyResolver resolver = new KeyResolver(settings, name -> name.equals(TrafficFeed.KEY_NAME) ? KEY : null);
        HttpSource failing = (url, params) -> {
            throw new IOException("GET " + url + "?key=" + params.get("key") + " failed");
        };
        TrafficFeed f = new TrafficFeed(failing, FeedOptions.defaultsFor("traffic"), resolver, NOW);
        FeedController c = new FeedController(List.of(f), () -> List.of(AdsbFeedTest.AREA), Map.of("traffic", Duration.ofMillis(40)),
                new ControllerOptions(10_000, 5000), NOW);
        try {
            c.start();
            ControllerFixtures.await(() -> c.status().get("traffic").lastError() != null, 3000, "the error");
            String e = c.status().get("traffic").lastError();
            assertFalse(e.contains(KEY), e);
            assertTrue(e.contains("***"), e);
        } finally {
            c.stop();
        }
    }
}

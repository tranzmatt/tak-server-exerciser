package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AdsbFeedTest {
    static final Area AREA = new Area("t", 27.9506, -82.4572, 60); // same as tools/gen_golden_feeds.py

    private static AdsbFeed feed(HttpSource http) {
        return new AdsbFeed(http, FeedOptions.defaultsFor("adsb"));
    }

    private static List<String> xml(List<CotEvent> events) {
        return events.stream().map(e -> GoldenSupport.oneLine(e.toXml(GoldenSupport.NOW))).toList();
    }

    @Test
    void eventsMatchPythonGolden() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("adsb.json"));
        assertEquals(GoldenSupport.goldenLines("adsb.xml"), xml(feed(http).fetch(List.of(AREA))));
    }

    @Test
    void requestMatchesPython() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("adsb.json"));
        feed(http).fetch(List.of(AREA));
        assertEquals(GoldenSupport.goldenLines("adsb.requests.txt"), http.requests);
    }

    @Test
    void radiusRoundsHalfEvenAndClamps() throws Exception {
        FakeHttp http = new FakeHttp("{\"ac\":[]}");
        double[] radii = {4.63, 0.1, 1e6, 6.945, 9.26}; // Python gives 2, 1, 250, 4, 5
        for (double r : radii) {
            feed(http).fetch(List.of(new Area("t", 1, 2, r)));
        }
        List<String> tails = http.requests.stream().map(r -> r.substring(r.lastIndexOf('/') + 1)).toList();
        assertEquals(List.of("2", "1", "250", "4", "5"), tails);
    }

    @Test
    void skipsAircraftWithoutPositionOrHex() throws Exception {
        FakeHttp http = new FakeHttp("{\"ac\":[{\"hex\":\"aaaaaa\",\"lat\":1,\"lon\":2},{\"hex\":\"bbbbbb\",\"lat\":null,\"lon\":2},"
                + "{\"lat\":1,\"lon\":2},{\"hex\":\"\",\"lat\":1,\"lon\":2},{\"hex\":\"cccccc\",\"lat\":91,\"lon\":2}]}");
        List<CotEvent> events = feed(http).fetch(List.of(AREA));
        assertEquals(1, events.size(), "only the aircraft with a hex and a valid position");
        assertEquals("exerciser-adsb-aaaaaa", events.get(0).uid());
    }

    @Test
    void rotorcraftCategoryA7IsHelicopterType() throws Exception {
        FakeHttp http = new FakeHttp("{\"ac\":[{\"hex\":\"AbCdEf\",\"lat\":1,\"lon\":2,\"category\":\"A7\"},"
                + "{\"hex\":\"111111\",\"lat\":1,\"lon\":2,\"category\":\"A3\"}]}");
        List<String> out = xml(feed(http).fetch(List.of(AREA)));
        assertTrue(out.get(0).contains("uid=\"exerciser-adsb-abcdef\" type=\"a-n-A-C-H\""), out.get(0));
        assertTrue(out.get(0).contains("callsign=\"ABCDEF\""), "falls back to the upper-case hex: " + out.get(0));
        assertTrue(out.get(1).contains("type=\"a-n-A-C-F\""), out.get(1));
    }

    @Test
    void dedupesByUidAcrossAreas() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("adsb.json"));
        List<CotEvent> events = feed(http).fetch(List.of(AREA, new Area("u", 28.0, -82.0, 60)));
        assertEquals(2, events.size());
        assertEquals(2, http.requests.size(), "each area is still queried");
    }

    @Test
    void honoursMaxEntities() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("adsb.json"));
        AdsbFeed capped = new AdsbFeed(http, new FeedOptions(Duration.ofSeconds(15), 60, 1));
        assertEquals(1, capped.fetch(List.of(AREA)).size());
    }

    @Test
    void toEventHandlesMissingAndOddFields() {
        AdsbFeed f = feed(new FakeHttp("{}"));
        assertNull(f.toEvent(Map.of("hex", "abc123", "lat", "not a number", "lon", 2L)));
        CotEvent e = f.toEvent(Map.of("hex", "abc123", "lat", 1L, "lon", 2L, "alt_baro", "ground"));
        assertTrue(e.toXml(GoldenSupport.NOW).contains("hae=\"9999999.0\""), "ground altitude is unknown, not a number");
    }

    @Test
    void emptyOrMissingAcListIsFine() throws Exception {
        assertEquals(0, feed(new FakeHttp("{}")).fetch(List.of(AREA)).size());
        assertEquals(0, feed(new FakeHttp("{\"ac\":null}")).fetch(List.of(AREA)).size());
    }
}

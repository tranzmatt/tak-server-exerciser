package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class UsgsFeedTest {
    private static final Area DC = new Area("dc", 38.9, -77.0, 60);
    private static final Area ALASKA = new Area("ak", 58.4, -155.8, 100);

    private static UsgsFeed feed(HttpSource http) {
        return new UsgsFeed(http, FeedOptions.defaultsFor("usgs"));
    }

    private static List<String> xml(List<CotEvent> events) {
        return events.stream().map(e -> GoldenSupport.oneLine(e.toXml(GoldenSupport.NOW))).toList();
    }

    private static String quake(String id, String coordinates, String properties) {
        return "{\"id\":\"" + id + "\",\"geometry\":{\"coordinates\":" + coordinates + "},\"properties\":" + properties + "}";
    }

    private static List<String> linesFor(String... features) throws Exception {
        String body = "{\"features\":[" + String.join(",", features) + "]}";
        return xml(feed((url, p) -> body).fetch(List.of(DC)));
    }

    @Test
    void eventsAndRequestsMatchThePythonGolden() throws Exception {
        for (String[] c : new String[][] {{"usgs", "dc"}, {"usgs_ak", "ak"}}) {
            FakeHttp http = new FakeHttp(GoldenSupport.fixture("usgs.json"));
            List<CotEvent> events = feed(http).fetch(List.of(c[1].equals("dc") ? DC : ALASKA));
            assertEquals(GoldenSupport.goldenLines(c[0] + ".xml"), xml(events));
            assertEquals(GoldenSupport.goldenLines(c[0] + ".requests.txt"), http.requests);
        }
    }

    @Test
    void quakesOutsideEveryAreaAreDropped() throws Exception {
        List<CotEvent> events = feed(new FakeHttp(GoldenSupport.fixture("usgs.json"))).fetch(List.of(DC));
        assertEquals(List.of("exerciser-usgs-us1"), events.stream().map(CotEvent::uid).toList());
    }

    @Test
    void nullMagnitudeAndDepthReadSensibly() throws Exception {
        String line = linesFor(quake("a", "[-77.0,38.9,null]", "{\"mag\":null,\"place\":null,\"time\":0,\"url\":null}")).get(0);
        assertTrue(line.contains("callsign=\"M? quake\""), line);
        assertTrue(line.contains("hae=\"9999999.0\""), line);
        assertTrue(line.contains("<remarks>unknown location | 1970-01-01 00:00 UTC</remarks>"), line);
    }

    @Test
    void magnitudeFiveIsMagenta() throws Exception {
        List<String> lines = linesFor(quake("a", "[-77.0,38.9]", "{\"mag\":5,\"time\":0}"),
                quake("b", "[-77.0,38.9]", "{\"mag\":4.9,\"time\":0}"));
        assertTrue(lines.get(0).contains("argb=\"" + Geo.MAGENTA + "\""), lines.get(0));
        assertTrue(lines.get(1).contains("argb=\"" + Geo.PURPLE + "\""), lines.get(1));
    }

    @Test
    void brokenFeaturesAreSkipped() throws Exception {
        assertEquals(1, linesFor("7", "{\"id\":\"x\",\"geometry\":null,\"properties\":{}}",
                quake("b", "[\"x\",\"y\"]", "{\"time\":0}"), quake("c", "[-77.0,99]", "{\"time\":0}"),
                quake("d", "[-77.0,38.9]", "{\"mag\":1}"), quake("e", "[-77.0,38.9]", "{\"time\":1e300}"),
                quake("ok", "[-77.0,38.9]", "{\"time\":0}")).size());
    }
}

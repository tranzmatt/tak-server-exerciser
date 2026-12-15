package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EonetFeedTest {
    private static EonetFeed feed(HttpSource http) {
        return new EonetFeed(http, FeedOptions.defaultsFor("eonet"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> obj(String json) {
        return (Map<String, Object>) Json.parse(json);
    }

    private static String xml(CotEvent e) {
        return e.toXml(GoldenSupport.NOW);
    }

    @Test
    void eventsMatchPythonGolden() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("eonet.json"));
        List<String> out = feed(http).fetch(List.of(AdsbFeedTest.AREA)).stream()
                .map(e -> GoldenSupport.oneLine(xml(e))).toList();
        assertEquals(GoldenSupport.goldenLines("eonet.xml"), out);
    }

    @Test
    void requestMatchesPython() throws Exception {
        FakeHttp http = new FakeHttp(GoldenSupport.fixture("eonet.json"));
        feed(http).fetch(List.of(AdsbFeedTest.AREA));
        assertEquals(GoldenSupport.goldenLines("eonet.requests.txt"), http.requests);
    }

    @Test
    void colorByCategory() {
        EonetFeed f = feed(new FakeHttp("{}"));
        String flood = "{\"id\":\"E1\",\"title\":\"T\",\"categories\":[{\"id\":\"%s\",\"title\":\"C\"}],"
                + "\"geometry\":[{\"type\":\"Point\",\"coordinates\":[-82.5,27.5]}]}";
        assertTrue(xml(f.toEvent(obj(flood.formatted("floods")))).contains("<color argb=\"" + Geo.BLUE + "\""));
        assertTrue(xml(f.toEvent(obj(flood.formatted("volcanoes")))).contains("<color argb=\"" + Geo.RED + "\""));
        assertTrue(xml(f.toEvent(obj(flood.formatted("somethingNew")))).contains("<color argb=\"" + Geo.ORANGE + "\""),
                "unknown categories get the default colour");
    }

    @Test
    void skipsEventsWithoutGeometry() {
        EonetFeed f = feed(new FakeHttp("{}"));
        assertNull(f.toEvent(obj("{\"id\":\"E1\",\"geometry\":[]}")));
        assertNull(f.toEvent(obj("{\"id\":\"E1\"}")));
        assertNull(f.toEvent(obj("{\"geometry\":[{\"type\":\"Point\",\"coordinates\":[1,2]}]}")), "no id");
        assertNull(f.toEvent(obj("{\"id\":\"E1\",\"geometry\":[{\"type\":\"LineString\",\"coordinates\":[[1,2]]}]}")));
        assertNull(f.toEvent(obj("{\"id\":\"E1\",\"geometry\":[{\"type\":\"Point\",\"coordinates\":[500,500]}]}")),
                "out-of-range coordinates are dropped, not thrown");
    }

    @Test
    void usesTheLatestGeometryAndWritesMagnitudeLikePython() {
        EonetFeed f = feed(new FakeHttp("{}"));
        CotEvent e = f.toEvent(obj("{\"id\":\"E2\",\"title\":\"Big Fire\",\"categories\":[{\"id\":\"wildfires\",\"title\":\"Wildfires\"}],"
                + "\"geometry\":[{\"type\":\"Point\",\"coordinates\":[10,20],\"date\":\"old\"},"
                + "{\"type\":\"Point\",\"coordinates\":[-82.5,27.5],\"date\":\"2026-01-01T00:00:00Z\","
                + "\"magnitudeValue\":15600000.0,\"magnitudeUnit\":\"acres\"}]}"));
        String x = xml(e);
        assertTrue(x.contains("lat=\"27.500000\" lon=\"-82.500000\""), x);
        assertTrue(x.contains("Big Fire | Wildfires | 15600000.0 acres | 2026-01-01T00:00:00Z"), x);
        CotEvent whole = f.toEvent(obj("{\"id\":\"E3\",\"title\":\"Quake\",\"categories\":[],"
                + "\"geometry\":[{\"type\":\"Point\",\"coordinates\":[1,2],\"magnitudeValue\":5,\"magnitudeUnit\":\"M\"}]}"));
        assertTrue(xml(whole).contains("Quake | 5 M"), "an integer magnitude has no decimal point: " + xml(whole));
    }

    @Test
    void titleFallsBackToIdAndEmptyPartsAreDropped() {
        CotEvent e = feed(new FakeHttp("{}")).toEvent(obj("{\"id\":\"E4\",\"geometry\":[{\"type\":\"Point\",\"coordinates\":[1,2]}]}"));
        String x = xml(e);
        assertTrue(x.contains("callsign=\"E4\""), x);
        assertTrue(!x.contains("<remarks>"), "nothing to say, so no remarks element: " + x);
    }
}

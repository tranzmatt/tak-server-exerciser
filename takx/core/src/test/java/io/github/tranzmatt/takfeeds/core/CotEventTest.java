package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CotEventTest {
    @SuppressWarnings("unchecked")
    private static CotEvent fromCase(Map<String, Object> c) {
        CotEvent.Builder b = CotEvent.builder((String) c.get("uid"), (String) c.get("type"),
                Json.num(c.get("lat")), Json.num(c.get("lon")));
        if (c.containsKey("hae")) b.hae(Json.num(c.get("hae")));
        if (c.containsKey("ce")) b.ce(Json.num(c.get("ce")));
        if (c.containsKey("le")) b.le(Json.num(c.get("le")));
        if (c.containsKey("how")) b.how((String) c.get("how"));
        if (c.containsKey("callsign")) b.callsign((String) c.get("callsign"));
        if (c.containsKey("remarks")) b.remarks((String) c.get("remarks"));
        if (c.containsKey("course")) b.course(Json.num(c.get("course")));
        if (c.containsKey("speed_ms")) b.speedMs(Json.num(c.get("speed_ms")));
        if (c.containsKey("stale_seconds")) b.staleSeconds(Json.num(c.get("stale_seconds")));
        if (c.containsKey("stroke_weight")) b.strokeWeight(Json.num(c.get("stroke_weight")));
        if (c.containsKey("stroke_color")) b.strokeColor(((Number) c.get("stroke_color")).intValue());
        if (c.containsKey("fill_color")) b.fillColor(((Number) c.get("fill_color")).intValue());
        if (c.containsKey("color")) b.color(((Number) c.get("color")).intValue());
        if (c.containsKey("icon")) b.icon((String) c.get("icon"));
        if (c.containsKey("shape")) {
            List<double[]> pts = new ArrayList<>();
            for (Object p : (List<Object>) c.get("shape")) {
                List<Object> pair = (List<Object>) p;
                pts.add(new double[] {Json.num(pair.get(0)), Json.num(pair.get(1))});
            }
            b.shape(pts);
        }
        return b.build();
    }

    @Test
    @SuppressWarnings("unchecked")
    void matchesPythonGoldenForEveryCase() {
        List<Object> cases = (List<Object>) Json.parse(GoldenSupport.resource("cot_cases.json"));
        List<String> golden = GoldenSupport.goldenLines("cot_cases.xml");
        assertEquals(cases.size(), golden.size());
        for (int i = 0; i < cases.size(); i++) {
            Map<String, Object> c = (Map<String, Object>) cases.get(i);
            String xml = GoldenSupport.oneLine(fromCase(c).toXml(GoldenSupport.NOW));
            assertEquals(golden.get(i), xml, "case " + c.get("name"));
        }
    }

    @Test
    void rejectsOutOfRangeCoordinates() {
        assertThrows(IllegalArgumentException.class, () -> CotEvent.builder("u", "t", 91, 0).build());
        assertThrows(IllegalArgumentException.class, () -> CotEvent.builder("u", "t", 0, -181).build());
        assertThrows(IllegalArgumentException.class, () -> CotEvent.builder("u", "t", Double.NaN, 0).build());
    }

    @Test
    void uidAccessorAndDefaults() {
        CotEvent e = CotEvent.builder("exerciser-x-1", "a-n-A-C-F", 1, 2).build();
        assertEquals("exerciser-x-1", e.uid());
        assertEquals(CotEvent.UNKNOWN, 9999999.0);
        assertTrue(e.toXml(GoldenSupport.NOW).contains("how=\"m-g\""));
        assertTrue(e.toXml(GoldenSupport.NOW).contains("stale=\"2026-01-01T00:05:00.123Z\""), "default stale is 300 s");
    }

    @Test
    void ellipseXmlGoesBeforeRemarks() {
        String xml = CotEvent.builder("p", "u-d-c-c", 1, 2).remarks("area").ellipseMeters(1000.0).build()
                .toXml(GoldenSupport.NOW);
        int ellipse = xml.indexOf("<shape><ellipse major=\"1000.0\" minor=\"1000.0\" angle=\"360\" /></shape>");
        assertTrue(ellipse > 0, xml);
        assertTrue(ellipse < xml.indexOf("<remarks>"), xml);
    }

    @Test
    void circlesCarryTheirStrokeAndFill() {
        String xml = CotEvent.builder("c", "u-d-c-c", 1, 2).ellipseMeters(500.0).strokeColor(Geo.BLUE).fillColor(0x330000ff)
                .strokeWeight(3).build().toXml(GoldenSupport.NOW);
        assertTrue(xml.contains("<strokeColor value=\"" + Geo.BLUE + "\" />"), xml);
        assertTrue(xml.contains("<strokeWeight value=\"3.0\" />"), xml);
        assertTrue(xml.contains("<fillColor value=\"" + 0x330000ff + "\" />"), xml);
    }

    @Test
    void deleteEventNamesTheTargetAndForcesTheDelete() {
        String xml = CotEvent.builder("del-1", "t-x-d-d", 0, 0).how("h-g-i-g-o").deleting("exerciser-pin", "b-m-p-s-m")
                .build().toXml(GoldenSupport.NOW);
        assertTrue(xml.contains("type=\"t-x-d-d\""), xml);
        assertTrue(xml.contains("<link uid=\"exerciser-pin\" relation=\"p-p\" type=\"b-m-p-s-m\" />"), xml);
        assertTrue(xml.contains("<__forcedelete />"), xml);
    }
}

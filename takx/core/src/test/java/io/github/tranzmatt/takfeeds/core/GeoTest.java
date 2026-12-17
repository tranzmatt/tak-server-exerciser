package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import org.junit.jupiter.api.Test;

class GeoTest {
    @SuppressWarnings("unchecked")
    private static Map<String, Object> geo(String json) {
        return (Map<String, Object>) Json.parse(json);
    }

    @Test
    void bboxMatchesPython() {
        assertArrayEquals(new double[] {-83.06736070700855, 27.41161329500539, -81.84703929299145, 28.48958670499461},
                Geo.bbox(27.9506, -82.4572, 60), 1e-12);
    }

    @Test
    void bboxClampsAtPolesAndAntimeridian() {
        assertArrayEquals(new double[] {0.23776500179661753, 88.10337765001798, 180.0, 90.0},
                Geo.bbox(89.9, 179.9, 200), 1e-12);
        assertArrayEquals(new double[] {-180.0, -90.0, 180.0, -85.49844412504491},
                Geo.bbox(-89.99, -179.99, 500), 1e-12);
    }

    @Test
    void geometryCenterPointPolygonMultiPolygon() {
        assertArrayEquals(new double[] {27.5, -82.5}, Geo.geometryCenter(geo("{\"type\":\"Point\",\"coordinates\":[-82.5,27.5]}")));
        assertArrayEquals(new double[] {1.0, 1.0}, Geo.geometryCenter(
                geo("{\"type\":\"Polygon\",\"coordinates\":[[[0,0],[2,0],[2,2],[0,2],[0,0]]]}")), "closing vertex is not double counted");
        assertArrayEquals(new double[] {11.0, 11.0}, Geo.geometryCenter(
                geo("{\"type\":\"MultiPolygon\",\"coordinates\":[[[[10,10],[12,10],[12,12],[10,12]]]]}")));
    }

    @Test
    void geometryCenterRejectsBadInput() {
        assertNull(Geo.geometryCenter(null));
        assertNull(Geo.geometryCenter(geo("{\"type\":\"Polygon\",\"coordinates\":[[]]}")));
        assertNull(Geo.geometryCenter(geo("{\"type\":\"LineString\",\"coordinates\":[]}")));
        assertNull(Geo.geometryCenter(geo("{\"type\":\"Point\",\"coordinates\":[1]}")));
        assertNull(Geo.geometryCenter(geo("{\"type\":\"Point\",\"coordinates\":\"x\"}")));
    }

    @Test
    void argbIsSigned() {
        assertEquals(-65536, Geo.argb(255, 255, 0, 0));
        assertEquals(0x00112233, Geo.argb(0, 0x11, 0x22, 0x33));
    }

    @Test
    void colorsMatchPython() {
        assertEquals(-1696226, Geo.RED);
        assertEquals(-29696, Geo.ORANGE);
        assertEquals(-14124801, Geo.BLUE);
        assertEquals(-6265806, Geo.BROWN);
    }

    @Test
    void unitConstantsMatchPython() {
        assertEquals(0.3048, Geo.FT_TO_M);
        assertEquals(1.852, Geo.KM_PER_NM);
        assertEquals(0.514444, Geo.KNOTS_TO_MS);
    }

    @Test
    void distanceKmIsGreatCircle() {
        assertEquals(111.19, Geo.distanceKm(0, 0, 1, 0), 0.01, "one degree of latitude");
        assertEquals(111.19, Geo.distanceKm(0, 0, 0, 1), 0.01, "one degree of longitude at the equator");
        assertEquals(0.0, Geo.distanceKm(27.95, -82.46, 27.95, -82.46));
        assertEquals(Geo.distanceKm(27.9, -82.4, 28.5, -81.4), Geo.distanceKm(28.5, -81.4, 27.9, -82.4), 1e-9, "symmetric");
        assertEquals(20015.09, Geo.distanceKm(0, 0, 0, 180), 0.5, "half way round the world");
    }

    @Test
    void destinationGoesTheGivenDistance() {
        double[] north = Geo.destination(0, 0, 0, 111.195);
        assertEquals(1.0, north[0], 0.001);
        assertEquals(0.0, north[1], 0.001);
    }

    @Test
    void simplifyRingThinsToTheLimitAndDropsTheClosingPoint() {
        java.util.List<double[]> ring = new java.util.ArrayList<>();
        for (int i = 0; i < 100; i++) {
            ring.add(new double[] {i, i});
        }
        ring.add(new double[] {0, 0});
        assertEquals(40, Geo.simplifyRing(ring, 40).size());
        assertEquals(100, Geo.simplifyRing(ring, 200).size());
    }

    @Test
    void pointInRingTellsInsideFromOutside() {
        java.util.List<double[]> square = java.util.List.of(
                new double[] {0, 0}, new double[] {2, 0}, new double[] {2, 2}, new double[] {0, 2});
        assertEquals(true, Geo.pointInRing(1, 1, square));
        assertEquals(false, Geo.pointInRing(3, 1, square));
    }
}

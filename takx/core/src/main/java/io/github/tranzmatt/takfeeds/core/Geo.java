package io.github.tranzmatt.takfeeds.core;

import java.util.List;
import java.util.Map;

/** Small geodesy helpers and the shared marker palette (ports of {@code feeds/python/src/tak_feeds/geo.py}). */
public final class Geo {
    public static final double KM_PER_NM = 1.852;
    public static final double KNOTS_TO_MS = 0.514444;
    public static final double FT_TO_M = 0.3048;

    public static final int RED = argb(255, 230, 30, 30);
    public static final int ORANGE = argb(255, 255, 140, 0);
    public static final int AMBER = argb(255, 255, 200, 0);
    public static final int YELLOW = argb(255, 255, 235, 59);
    public static final int MAGENTA = argb(255, 220, 40, 200);
    public static final int PURPLE = argb(255, 140, 70, 220);
    public static final int BLUE = argb(255, 40, 120, 255);
    public static final int CYAN = argb(255, 0, 200, 220);
    public static final int GREEN = argb(255, 60, 190, 90);
    public static final int BROWN = argb(255, 160, 100, 50);

    private Geo() {}

    /** Packs a colour into the signed 32-bit int TAK uses for strokeColor, fillColor and colour markers. */
    public static int argb(int a, int r, int g, int b) {
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /** Great-circle distance in kilometres (haversine, mean Earth radius). */
    public static double distanceKm(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dp = p2 - p1;
        double dl = Math.toRadians(lon2 - lon1);
        double h = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * 6371.0088 * Math.asin(Math.min(1.0, Math.sqrt(h)));
    }

    /** {@code {minLon, minLat, maxLon, maxLat}} around a point, clamped to valid ranges. */
    public static double[] bbox(double lat, double lon, double radiusKm) {
        double dlat = radiusKm / 111.32;
        double cosLat = Math.max(Math.cos(Math.toRadians(lat)), 0.01);
        double dlon = radiusKm / (111.32 * cosLat);
        return new double[] {
            Math.max(-180.0, lon - dlon), Math.max(-90.0, lat - dlat),
            Math.min(180.0, lon + dlon), Math.min(90.0, lat + dlat)};
    }

    /** Representative {@code {lat, lon}} for a GeoJSON Point, Polygon or MultiPolygon, else null. */
    public static double[] geometryCenter(Map<String, Object> geom) {
        if (geom == null) {
            return null;
        }
        try {
            Object kind = geom.get("type");
            Object coords = geom.get("coordinates");
            if ("Point".equals(kind)) {
                List<?> c = (List<?>) coords;
                return new double[] {((Number) c.get(1)).doubleValue(), ((Number) c.get(0)).doubleValue()};
            }
            if ("Polygon".equals(kind)) {
                return ringCentroid((List<?>) ((List<?>) coords).get(0));
            }
            if ("MultiPolygon".equals(kind)) {
                return ringCentroid((List<?>) ((List<?>) ((List<?>) ((List<?>) coords).get(0)).get(0)));
            }
        } catch (ClassCastException | IndexOutOfBoundsException | NullPointerException e) {
            return null;
        }
        return null;
    }

    /** Vertex-average centroid of a ring of {@code [lon, lat]} points as {@code {lat, lon}}; null if empty. */
    private static double[] ringCentroid(List<?> ring) {
        int n = ring.size();
        if (n > 1 && samePoint((List<?>) ring.get(0), (List<?>) ring.get(n - 1))) {
            n--;
        }
        if (n == 0) {
            return null;
        }
        double lon = 0;
        double lat = 0;
        for (int i = 0; i < n; i++) {
            List<?> p = (List<?>) ring.get(i);
            lon += ((Number) p.get(0)).doubleValue();
            lat += ((Number) p.get(1)).doubleValue();
        }
        return new double[] {lat / n, lon / n};
    }

    private static boolean samePoint(List<?> a, List<?> b) {
        return ((Number) a.get(0)).doubleValue() == ((Number) b.get(0)).doubleValue()
                && ((Number) a.get(1)).doubleValue() == ((Number) b.get(1)).doubleValue();
    }
}

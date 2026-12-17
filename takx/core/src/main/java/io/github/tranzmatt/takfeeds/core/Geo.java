package io.github.tranzmatt.takfeeds.core;

import java.util.ArrayList;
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

    private static final double EARTH_RADIUS_KM = 6371.0088;

    /** The point reached going {@code km} from (lat, lon) along a bearing, as {@code {lat, lon}}. */
    static double[] destination(double lat, double lon, double bearingDeg, double km) {
        double d = km / EARTH_RADIUS_KM;
        double b = Math.toRadians(bearingDeg);
        double p1 = Math.toRadians(lat);
        double l1 = Math.toRadians(lon);
        double p2 = Math.asin(Math.sin(p1) * Math.cos(d) + Math.cos(p1) * Math.sin(d) * Math.cos(b));
        double l2 = l1 + Math.atan2(Math.sin(b) * Math.sin(d) * Math.cos(p1), Math.cos(d) - Math.sin(p1) * Math.sin(p2));
        double wrapped = (Math.toDegrees(l2) + 540) % 360;
        return new double[] {Math.toDegrees(p2), (wrapped < 0 ? wrapped + 360 : wrapped) - 180};
    }

    /**
     * Outer rings (lists of {@code {lon, lat}}) of a GeoJSON Polygon, MultiPolygon or GeometryCollection. A ring
     * that is empty or has a point that is not a position on the globe is left out.
     */
    static List<List<double[]>> outerRings(Map<String, Object> geom) {
        List<List<double[]>> out = new ArrayList<>();
        addOuterRings(geom, out);
        return out;
    }

    private static void addOuterRings(Object geom, List<List<double[]>> out) {
        if (!(geom instanceof Map<?, ?> g)) {
            return;
        }
        Object kind = g.get("type");
        if ("GeometryCollection".equals(kind) && g.get("geometries") instanceof List<?> parts) {
            parts.forEach(part -> addOuterRings(part, out));
        } else if (g.get("coordinates") instanceof List<?> coords && !coords.isEmpty()) {
            if ("Polygon".equals(kind)) {
                addRing(coords.get(0), out);
            } else if ("MultiPolygon".equals(kind)) {
                for (Object polygon : coords) {
                    if (polygon instanceof List<?> p && !p.isEmpty()) {
                        addRing(p.get(0), out);
                    }
                }
            }
        }
    }

    private static void addRing(Object ring, List<List<double[]>> out) {
        if (!(ring instanceof List<?> points) || points.isEmpty()) {
            return;
        }
        List<double[]> parsed = new ArrayList<>(points.size());
        for (Object o : points) {
            if (!(o instanceof List<?> p) || p.size() < 2 || !(p.get(0) instanceof Number lon)
                    || !(p.get(1) instanceof Number lat)
                    || !(Math.abs(lon.doubleValue()) <= 180) || !(Math.abs(lat.doubleValue()) <= 90)) {
                return;
            }
            parsed.add(new double[] {lon.doubleValue(), lat.doubleValue()});
        }
        out.add(parsed);
    }

    /** Vertex-average centroid of a non-empty ring as {@code {lat, lon}}; a repeated closing point counts once. */
    static double[] centroid(List<double[]> ring) {
        List<double[]> open = unclosed(ring);
        double lon = 0;
        double lat = 0;
        for (double[] p : open) {
            lon += p[0];
            lat += p[1];
        }
        return new double[] {lat / open.size(), lon / open.size()};
    }

    /** Planar area of a ring in square degrees, for comparing pieces that lie close together. */
    static double area(List<double[]> ring) {
        double twice = 0;
        for (int i = 0, n = ring.size(); i < n; i++) {
            double[] a = ring.get(i);
            double[] b = ring.get((i + 1) % n);
            twice += a[0] * b[1] - b[0] * a[1];
        }
        return Math.abs(twice) / 2;
    }

    static boolean pointInRing(double lat, double lon, List<double[]> ring) {
        boolean inside = false;
        for (int i = 0, n = ring.size(); i < n; i++) {
            double[] a = ring.get(i);
            double[] b = ring.get((i + 1) % n);
            if ((a[1] > lat) != (b[1] > lat) && lon < (b[0] - a[0]) * (lat - a[1]) / (b[1] - a[1]) + a[0]) {
                inside = !inside;
            }
        }
        return inside;
    }

    /** Thins a ring to at most {@code maxPoints} vertices at an even stride, without the closing point. */
    static List<double[]> simplifyRing(List<double[]> ring, int maxPoints) {
        List<double[]> open = unclosed(ring);
        if (open.size() <= maxPoints) {
            return open;
        }
        double step = (double) open.size() / maxPoints;
        List<double[]> out = new ArrayList<>(maxPoints);
        for (int i = 0; i < maxPoints; i++) {
            out.add(open.get((int) (i * step)));
        }
        return out;
    }

    private static List<double[]> unclosed(List<double[]> ring) {
        int n = ring.size();
        boolean closed = n > 1 && ring.get(0)[0] == ring.get(n - 1)[0] && ring.get(0)[1] == ring.get(n - 1)[1];
        return closed ? ring.subList(0, n - 1) : ring;
    }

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
        return 2 * EARTH_RADIUS_KM * Math.asin(Math.min(1.0, Math.sqrt(h)));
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

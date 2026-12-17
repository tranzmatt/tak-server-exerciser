"""Small geodesy helpers (no third-party dependencies)."""

from __future__ import annotations

import math

EARTH_RADIUS_KM = 6371.0088
KM_PER_NM = 1.852
KNOTS_TO_MS = 0.514444
FT_TO_M = 0.3048


def haversine_km(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dphi = p2 - p1
    dlmb = math.radians(lon2 - lon1)
    a = math.sin(dphi / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dlmb / 2) ** 2
    return 2 * EARTH_RADIUS_KM * math.asin(math.sqrt(a))


def bbox(lat: float, lon: float, radius_km: float) -> tuple[float, float, float, float]:
    """Return (min_lon, min_lat, max_lon, max_lat) around a point, clamped to valid ranges."""
    dlat = radius_km / 111.32
    cos_lat = max(math.cos(math.radians(lat)), 0.01)
    dlon = radius_km / (111.32 * cos_lat)
    return (
        max(-180.0, lon - dlon),
        max(-90.0, lat - dlat),
        min(180.0, lon + dlon),
        min(90.0, lat + dlat),
    )


def ring_centroid(ring: list[list[float]]) -> tuple[float, float]:
    """Vertex-average centroid of a GeoJSON ring of [lon, lat] points. Returns (lat, lon)."""
    pts = ring[:-1] if len(ring) > 1 and ring[0] == ring[-1] else ring
    lon = sum(p[0] for p in pts) / len(pts)
    lat = sum(p[1] for p in pts) / len(pts)
    return lat, lon


def ring_area(ring: list[list[float]]) -> float:
    """Planar area of a ring in square degrees, for comparing pieces that lie close together."""
    return abs(sum(a[0] * b[1] - b[0] * a[1] for a, b in zip(ring, ring[1:] + ring[:1]))) / 2


def geometry_center(geom: dict | None) -> tuple[float, float] | None:
    """Representative (lat, lon) for a GeoJSON Point, Polygon or MultiPolygon, else None."""
    if not geom:
        return None
    kind, coords = geom.get("type"), geom.get("coordinates")
    try:
        if kind == "Point":
            return coords[1], coords[0]
        if kind == "Polygon":
            return ring_centroid(coords[0])
        if kind == "MultiPolygon":
            return ring_centroid(coords[0][0])
    except (TypeError, IndexError, ZeroDivisionError):
        return None
    return None


def destination(lat: float, lon: float, bearing_deg: float, km: float) -> tuple[float, float]:
    """Point reached from (lat, lon) travelling km along a bearing. Returns (lat, lon)."""
    d, b = km / EARTH_RADIUS_KM, math.radians(bearing_deg)
    p1, l1 = math.radians(lat), math.radians(lon)
    p2 = math.asin(math.sin(p1) * math.cos(d) + math.cos(p1) * math.sin(d) * math.cos(b))
    l2 = l1 + math.atan2(math.sin(b) * math.sin(d) * math.cos(p1), math.cos(d) - math.sin(p1) * math.sin(p2))
    return math.degrees(p2), (math.degrees(l2) + 540) % 360 - 180


def outer_rings(geom: dict | None) -> list[list[list[float]]]:
    """Outer rings ([lon, lat] lists) of a Polygon, MultiPolygon or GeometryCollection."""
    if not geom:
        return []
    kind, coords = geom.get("type"), geom.get("coordinates")
    if kind == "Polygon" and coords:
        return [coords[0]]
    if kind == "MultiPolygon" and coords:
        return [poly[0] for poly in coords if poly]
    if kind == "GeometryCollection":
        return [r for g in geom.get("geometries") or [] for r in outer_rings(g)]
    return []


def point_in_ring(lat: float, lon: float, ring: list[list[float]]) -> bool:
    inside = False
    for (x1, y1), (x2, y2) in zip(ring, ring[1:] + ring[:1]):
        if (y1 > lat) != (y2 > lat) and lon < (x2 - x1) * (lat - y1) / (y2 - y1) + x1:
            inside = not inside
    return inside


def simplify_ring(ring: list[list[float]], max_points: int) -> list[list[float]]:
    """Thin a ring to at most max_points vertices (even stride, unclosed)."""
    pts = ring[:-1] if len(ring) > 1 and ring[0] == ring[-1] else list(ring)
    if len(pts) <= max_points:
        return pts
    step = len(pts) / max_points
    return [pts[int(i * step)] for i in range(max_points)]


def argb(a: int, r: int, g: int, b: int) -> int:
    """Pack colour into the signed 32-bit int TAK uses for strokeColor / fillColor."""
    v = (a << 24) | (r << 16) | (g << 8) | b
    return v - (1 << 32) if v >= (1 << 31) else v


# Marker palette shared by the feeds (signed ARGB ints).
RED = argb(255, 230, 30, 30)
ORANGE = argb(255, 255, 140, 0)
AMBER = argb(255, 255, 200, 0)
YELLOW = argb(255, 255, 235, 59)
MAGENTA = argb(255, 220, 40, 200)
PURPLE = argb(255, 140, 70, 220)
BLUE = argb(255, 40, 120, 255)
CYAN = argb(255, 0, 200, 220)
GREEN = argb(255, 60, 190, 90)
BROWN = argb(255, 160, 100, 50)

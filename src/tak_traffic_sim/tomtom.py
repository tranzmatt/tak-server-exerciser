"""Live road incidents (crashes, jams, closures, roadworks) from TomTom, as CoT.

Uses the TomTom Traffic Incident Details API (v5), which needs a free API key
from https://developer.tomtom.com/. Each incident becomes a colored map marker
and, when TomTom gives the affected stretch of road, a colored line along it.
Incidents that clear are deleted from the map.
"""

from __future__ import annotations

import hashlib
import json
import math
import urllib.parse
import xml.etree.ElementTree as ET
from datetime import datetime, timezone

from .sim import METERS_PER_DEG_LAT, cot_time

API_URL = "https://api.tomtom.com/traffic/services/5/incidentDetails"
FIELDS = (
    "{incidents{type,geometry{type,coordinates},properties{id,iconCategory,"
    "magnitudeOfDelay,events{description,code,iconCategory},startTime,endTime,"
    "from,to,length,delay,roadNumbers}}}"
)
MAX_RADIUS_M = 50_000  # TomTom limits the bounding box to 10,000 km²

CATEGORIES = {
    0: "Unknown", 1: "Accident", 2: "Fog", 3: "Dangerous conditions", 4: "Rain",
    5: "Ice", 6: "Jam", 7: "Lane closed", 8: "Road closed", 9: "Road works",
    10: "Wind", 11: "Flooding", 14: "Broken-down vehicle",
}
# Categories whose road stretch is worth drawing as a line.
LINE_CATEGORIES = {6, 7, 8, 9}

RED, ORANGE, YELLOW, BLUE, BLACK, WHITE = (
    0xFFFF0000, 0xFFFF8000, 0xFFFFFF00, 0xFF0080FF, 0xFF000000, 0xFFFFFFFF,
)
MARKER_TYPE = "b-m-p-s-m"  # spot map marker
LINE_TYPE = "u-d-f"  # polyline drawing


def signed_argb(color: int) -> int:
    """ATAK stores colors as signed 32-bit ARGB integers."""
    return color - (1 << 32) if color >= (1 << 31) else color


def color_for(category: int, magnitude: int) -> int:
    if category == 1 or category == 14:
        return RED
    if category == 8:
        return BLACK
    if category in (7, 9):
        return ORANGE
    if category == 6:
        return {1: YELLOW, 2: ORANGE, 3: RED}.get(magnitude, ORANGE)
    if category in (2, 3, 4, 5, 10, 11):
        return BLUE
    return WHITE


def bbox(lat: float, lon: float, radius_m: float) -> str:
    """minLon,minLat,maxLon,maxLat around a point."""
    r = min(radius_m, MAX_RADIUS_M)
    dlat = r / METERS_PER_DEG_LAT
    dlon = r / (METERS_PER_DEG_LAT * math.cos(math.radians(lat)))
    return f"{lon - dlon:.5f},{lat - dlat:.5f},{lon + dlon:.5f},{lat + dlat:.5f}"


def incidents_url(key: str, lat: float, lon: float, radius_m: float,
                  language: str = "en-US") -> str:
    query = urllib.parse.urlencode({
        "key": key,
        "bbox": bbox(lat, lon, radius_m),
        "fields": FIELDS,
        "language": language,
        "timeValidityFilter": "present",
    })
    return f"{API_URL}?{query}"


def redact(url: str) -> str:
    return url.split("key=")[0] + "key=REDACTED" if "key=" in url else url


def parse_incidents(data: bytes | str | dict) -> list[dict]:
    doc = data if isinstance(data, dict) else json.loads(data)
    return list(doc.get("incidents") or [])


def incident_uid(incident: dict) -> str:
    raw = str(incident.get("properties", {}).get("id") or json.dumps(incident, sort_keys=True))
    return "TOMTOM-" + hashlib.sha1(raw.encode()).hexdigest()[:16]


def _coords(incident: dict) -> list[tuple[float, float]]:
    """Geometry as a list of (lat, lon)."""
    geom = incident.get("geometry") or {}
    coords = geom.get("coordinates") or []
    if geom.get("type") == "Point":
        coords = [coords]
    out = []
    for c in coords:
        if isinstance(c, (list, tuple)) and len(c) >= 2:
            out.append((float(c[1]), float(c[0])))
    return out


def _decimate(points: list, limit: int = 100) -> list:
    if len(points) <= limit:
        return points
    step = (len(points) - 1) / (limit - 1)
    return [points[round(i * step)] for i in range(limit)]


def describe(incident: dict) -> tuple[str, str]:
    """(callsign, remarks) for an incident."""
    p = incident.get("properties", {})
    cat = CATEGORIES.get(p.get("iconCategory", 0), "Incident")
    roads = ", ".join(p.get("roadNumbers") or [])
    where = roads or p.get("from") or ""
    callsign = f"{cat}: {where}" if where else cat
    events = "; ".join(e.get("description", "") for e in p.get("events") or [] if e.get("description"))
    parts = [events or cat]
    if p.get("from") or p.get("to"):
        parts.append(f"from {p.get('from', '?')} to {p.get('to', '?')}")
    if p.get("delay"):
        parts.append(f"delay {round(p['delay'] / 60)} min")
    if p.get("length"):
        parts.append(f"{p['length'] / 1609.34:.1f} mi")
    severity = {1: "minor", 2: "moderate", 3: "major", 4: "closure"}.get(p.get("magnitudeOfDelay"))
    if severity:
        parts.append(f"{severity} delay")
    return callsign, ", ".join(parts) + " (TomTom)"


def _base_event(uid: str, cot_type: str, lat: float, lon: float, stale: float,
                now: datetime) -> ET.Element:
    ts = cot_time(now=now)
    event = ET.Element("event", {
        "version": "2.0", "uid": uid, "type": cot_type, "how": "h-g-i-g-o",
        "time": ts, "start": ts, "stale": cot_time(stale, now=now),
    })
    ET.SubElement(event, "point", {
        "lat": f"{lat:.6f}", "lon": f"{lon:.6f}", "hae": "9999999.0",
        "ce": "9999999.0", "le": "9999999.0",
    })
    return event


def incident_to_cot(incident: dict, *, stale_seconds: float = 900.0,
                    now: datetime | None = None) -> dict[str, bytes]:
    """CoT events for one incident: ``{uid: xml}`` for the marker and maybe a line."""
    now = now or datetime.now(timezone.utc)
    points = _coords(incident)
    if not points:
        return {}
    p = incident.get("properties", {})
    category = p.get("iconCategory", 0)
    color = signed_argb(color_for(category, p.get("magnitudeOfDelay", 0)))
    callsign, remarks = describe(incident)
    uid = incident_uid(incident)
    out = {}

    # Marker at the start of the incident (where traffic first hits it).
    lat, lon = points[0]
    marker = _base_event(uid, MARKER_TYPE, lat, lon, stale_seconds, now)
    d = ET.SubElement(marker, "detail")
    ET.SubElement(d, "contact", {"callsign": callsign})
    ET.SubElement(d, "color", {"argb": str(color)})
    ET.SubElement(d, "usericon", {"iconsetpath": f"COT_MAPPING_SPOTMAP/{MARKER_TYPE}/{color}"})
    ET.SubElement(d, "remarks").text = remarks
    out[uid] = ET.tostring(marker)

    if category in LINE_CATEGORIES and len(points) >= 2:
        line_uid = f"{uid}-line"
        line = _base_event(line_uid, LINE_TYPE, lat, lon, stale_seconds, now)
        d = ET.SubElement(line, "detail")
        for plat, plon in _decimate(points):
            ET.SubElement(d, "link", {"point": f"{plat:.6f},{plon:.6f}"})
        ET.SubElement(d, "contact", {"callsign": callsign})
        ET.SubElement(d, "strokeColor", {"value": str(color)})
        ET.SubElement(d, "strokeWeight", {"value": "6.0"})
        ET.SubElement(d, "labels_on", {"value": "false"})
        ET.SubElement(d, "remarks").text = remarks
        out[line_uid] = ET.tostring(line)
    return out


def delete_cot(uid: str, cot_type: str = MARKER_TYPE, now: datetime | None = None) -> bytes:
    """A CoT event that tells clients to remove ``uid`` from the map."""
    now = now or datetime.now(timezone.utc)
    event = _base_event(f"{uid}-delete", "t-x-d-d", 0.0, 0.0, 20.0, now)
    d = ET.SubElement(event, "detail")
    ET.SubElement(d, "link", {"uid": uid, "relation": "none", "type": cot_type})
    ET.SubElement(d, "__forcedelete")
    return ET.tostring(event)

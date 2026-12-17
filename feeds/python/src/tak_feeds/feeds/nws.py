"""Active US weather alerts from the National Weather Service API (no API key).

Most alerts have no geometry of their own, only a list of NWS zones. Zone polygons are
fetched once and cached, then drawn as shapes (coloured by severity) with a marker at the
nearest zone, so alerts appear where the weather is instead of stacking on one point.
"""

from __future__ import annotations

import hashlib
import logging
from datetime import datetime, timezone

from ..cot import CotEvent
from ..geo import (argb, destination, haversine_km, outer_rings, point_in_ring,
                   ring_area, ring_centroid, simplify_ring)
from .base import Area, Feed

log = logging.getLogger(__name__)
URL = "https://api.weather.gov/alerts/active"

# severity -> (stroke, fill) colours
COLORS = {
    "Extreme": (argb(255, 255, 0, 0), argb(60, 255, 0, 0)),
    "Severe": (argb(255, 255, 140, 0), argb(55, 255, 140, 0)),
    "Moderate": (argb(255, 255, 215, 0), argb(50, 255, 215, 0)),
}
MIN_RING_SPAN_DEG = 0.02  # ~2 km
DEFAULT_COLORS = (argb(255, 70, 130, 255), argb(45, 70, 130, 255))


def sample_points(area: Area, ring_points: int = 6) -> list[tuple[float, float]]:
    """Centre plus a ring of points, so alerts across the whole radius are found."""
    pts = [(area.lat, area.lon)]
    if ring_points > 0 and area.radius_km > 20:
        for i in range(ring_points):
            pts.append(destination(area.lat, area.lon, i * 360 / ring_points, area.radius_km * 0.6))
    return pts


WEEKDAYS = ("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")


def _until(props: dict, now: datetime) -> str:
    """'until Wed 7 PM' in the alert's own time zone: its end, else its expiry; empty if neither is ahead."""
    for key in ("ends", "expires"):
        try:
            when = datetime.fromisoformat(props[key])
            if when <= now:
                continue
        except (KeyError, TypeError, ValueError):
            continue
        minutes = f":{when.minute:02d}" if when.minute else ""
        return f"until {WEEKDAYS[when.weekday()]} {when.hour % 12 or 12}{minutes} {'PM' if when.hour >= 12 else 'AM'}"
    return ""


class NwsFeed(Feed):
    name = "nws"
    default_interval = 300.0
    default_stale = 1800.0
    description = "Active weather alerts as zone shapes + markers (US National Weather Service)"

    def __init__(self, http, options=None):
        super().__init__(http, options)
        self.shapes = bool(self.options.get("shapes", True))
        self.max_shapes_per_alert = int(self.options.get("max_shapes_per_alert", 6))
        self.max_shape_points = int(self.options.get("max_shape_points", 40))
        self.sample_ring = int(self.options.get("sample_ring_points", 6))
        self._zones: dict[str, list] = {}  # zone URL -> outer rings (cached for the process)

    # -- fetching ----------------------------------------------------------------
    def fetch(self, areas: list[Area]) -> list[CotEvent]:
        alerts: dict[str, tuple[dict, Area]] = {}
        ok, last_exc = 0, None
        for area in areas:
            for lat, lon in sample_points(area, self.sample_ring):
                try:
                    data = self.http.get_json(URL, {"point": f"{lat:.4f},{lon:.4f}", "status": "actual"})
                except Exception as exc:  # one bad sample point should not lose the rest
                    last_exc = exc
                    continue
                ok += 1
                for f in data.get("features") or []:
                    key = (f.get("properties") or {}).get("id") or f.get("id")
                    if key:
                        alerts.setdefault(key, (f, area))
        if not ok and last_exc:
            raise last_exc
        if ok:
            self._add_outlined(areas, alerts)
        events: list[CotEvent] = []
        for feature, area in alerts.values():
            events.extend(self.events_for(feature, area))
            if len(events) >= self.max_entities:
                break
        return events[: self.max_entities]

    def _add_outlined(self, areas: list[Area], alerts: dict) -> None:
        """Add alerts whose own outline reaches an area but falls between the sample points.

        Flood and storm warnings can be that narrow. If the national list cannot be had, the points stand.
        """
        try:
            data = self.http.get_json(URL, {"status": "actual"})
        except Exception as exc:
            log.debug("nws: national list unavailable: %s", exc)
            return
        for f in data.get("features") or []:
            key = (f.get("properties") or {}).get("id") or f.get("id")
            if not key or key in alerts:
                continue
            outline = outer_rings(f.get("geometry"))
            for area in areas:
                if self._near(outline, area):
                    alerts[key] = (f, area)
                    break

    def _zone_rings(self, url: str) -> list:
        if url not in self._zones:
            try:
                geom = self.http.get_json(url).get("geometry")
            except Exception as exc:
                log.debug("nws: zone %s unavailable: %s", url, exc)
                return []  # not cached: retry next poll
            self._zones[url] = outer_rings(geom)
        return self._zones[url]

    @staticmethod
    def _near(rings: list, area: Area) -> list:
        """(distance from the area's centre in km, ring) for each ring that reaches into the area."""
        near = []
        for ring in rings:
            if not ring:
                continue
            inside = point_in_ring(area.lat, area.lon, ring)
            xs, ys = [c[0] for c in ring], [c[1] for c in ring]
            if not inside and max(max(xs) - min(xs), max(ys) - min(ys)) < MIN_RING_SPAN_DEG:
                continue  # skip island fragments: they clutter the map
            close = inside or min(haversine_km(area.lat, area.lon, y, x) for x, y in ring[::3]) <= area.radius_km
            if close:
                clat, clon = ring_centroid(ring)
                near.append((0.0 if inside else haversine_km(area.lat, area.lon, clat, clon), ring))
        return near

    def _rings_near(self, feature: dict, area: Area) -> list:
        """Rings that reach into the area: every zone's largest piece first, then the rest, each nearest first.

        Coastal zones have hundreds of island pieces, which would otherwise use up the shapes of an alert.
        """
        props = feature.get("properties") or {}
        groups = [outer_rings(feature.get("geometry"))]
        if not groups[0]:
            groups = [self._zone_rings(url) for url in props.get("affectedZones") or []]
        largest, others = [], []
        for rings in groups:
            near = self._near(rings, area)
            if near:
                biggest = max(range(len(near)), key=lambda i: ring_area(near[i][1]))
                largest.append(near.pop(biggest))
                others.extend(near)
        return [r for tier in (largest, others) for _, r in sorted(tier, key=lambda t: t[0])]

    # -- conversion ----------------------------------------------------------------
    def _stale_for(self, props: dict, now: datetime) -> float:
        """Seconds until the later of the message expiry and the event's end; the default if both have passed.

        An active alert often carries an ``expires`` in the past while ``ends`` is still ahead.
        """
        left = []
        for key in ("expires", "ends"):
            try:
                left.append((datetime.fromisoformat(props[key]) - now).total_seconds())
            except (KeyError, TypeError, ValueError):
                continue
        if not left or max(left) <= 0:
            return self.stale_seconds
        return min(max(max(left), 60.0), 86400.0)

    def events_for(self, feature: dict, area: Area, now: datetime | None = None) -> list[CotEvent]:
        props = feature.get("properties") or {}
        alert_id = props.get("id") or feature.get("id")
        if not alert_id:
            return []
        now = now or datetime.now(timezone.utc)
        stale = self._stale_for(props, now)
        base = "exerciser-nws-" + hashlib.sha1(alert_id.encode()).hexdigest()[:16]
        event_name = props.get("event") or "Weather alert"
        summary = f"severity {props.get('severity') or '?'}, urgency {props.get('urgency') or '?'}"
        until = _until(props, now)
        if until:
            event_name = f"{event_name} {until}"
            summary = f"{summary}, {until}"
        remarks = "\n".join(r for r in (summary, props.get("headline"), props.get("areaDesc")) if r)
        rings = self._rings_near(feature, area)
        if rings:
            lat, lon = ring_centroid(rings[0])
        else:
            lat, lon = area.lat, area.lon
        stroke, fill = COLORS.get(props.get("severity"), DEFAULT_COLORS)
        out = [CotEvent(uid=base, type="b-m-p-s-m", lat=lat, lon=lon, how="h-e", callsign=event_name,
                        remarks=remarks, stale_seconds=stale, color=stroke)]
        if self.shapes:
            for i, ring in enumerate(rings[: self.max_shapes_per_alert]):
                clat, clon = ring_centroid(ring)
                outline = simplify_ring(ring, self.max_shape_points)
                outline.append(outline[0])  # TAK fills a shape only if it ends where it starts
                out.append(CotEvent(
                    uid=f"{base}-s{i}", type="u-d-f", lat=clat, lon=clon, how="h-e",
                    callsign=f"{event_name} (zone {i + 1})", remarks=remarks, stale_seconds=stale,
                    shape=outline, stroke_color=stroke, fill_color=fill,
                ))
        return out

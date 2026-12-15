"""Recent earthquakes from the USGS GeoJSON summary feeds (no API key)."""

from __future__ import annotations

from datetime import datetime, timezone

from ..cot import UNKNOWN, CotEvent
from ..geo import MAGENTA, PURPLE, haversine_km
from .base import Area, Feed

URL = "https://earthquake.usgs.gov/earthquakes/feed/v1.0/summary/{feed}.geojson"


class UsgsFeed(Feed):
    name = "usgs"
    default_interval = 300.0
    default_stale = 3600.0
    description = "Recent earthquakes (USGS)"

    def __init__(self, http, options=None):
        super().__init__(http, options)
        # e.g. significant_day, 2.5_day, 4.5_week, all_hour
        self.feed = str(self.options.get("feed", "2.5_day"))
        # false = send every quake worldwide, true = only those inside a configured area
        self.filter_to_areas = bool(self.options.get("filter_to_areas", True))

    def fetch(self, areas: list[Area]) -> list[CotEvent]:
        data = self.http.get_json(URL.format(feed=self.feed))
        events = []
        for f in data.get("features") or []:
            ev = self.to_event(f)
            if ev is None:
                continue
            if self.filter_to_areas and not any(
                haversine_km(a.lat, a.lon, ev.lat, ev.lon) <= a.radius_km for a in areas
            ):
                continue
            events.append(ev)
            if len(events) >= self.max_entities:
                break
        return events

    def to_event(self, feature: dict) -> CotEvent | None:
        try:
            lon, lat, *rest = feature["geometry"]["coordinates"]
            props = feature["properties"]
            depth_km = rest[0] if rest and rest[0] is not None else None
            mag = props.get("mag")
            when = datetime.fromtimestamp(props["time"] / 1000, timezone.utc)
            label = f"M{mag:.1f}" if isinstance(mag, (int, float)) else "M?"
            remarks = [props.get("place") or "unknown location", when.strftime("%Y-%m-%d %H:%M UTC")]
            if depth_km is not None:
                remarks.append(f"depth {depth_km:.1f} km")
            if props.get("url"):
                remarks.append(props["url"])
            return CotEvent(
                uid=f"exerciser-usgs-{feature['id']}",
                type="b-m-p-s-m",
                lat=float(lat),
                lon=float(lon),
                hae=-depth_km * 1000.0 if depth_km is not None else UNKNOWN,
                how="h-e",
                color=MAGENTA if isinstance(mag, (int, float)) and mag >= 5 else PURPLE,
                callsign=f"{label} quake",
                remarks=" | ".join(remarks),
                stale_seconds=self.stale_seconds,
            )
        except (KeyError, TypeError, ValueError):
            return None

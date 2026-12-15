"""Open natural events (wildfires, storms, volcanoes...) from NASA EONET (no API key)."""

from __future__ import annotations

from ..cot import CotEvent
from ..geo import BLUE, BROWN, CYAN, ORANGE, PURPLE, RED, YELLOW, bbox, geometry_center
from .base import Area, Feed

URL = "https://eonet.gsfc.nasa.gov/api/v3/events"


COLORS = {"wildfires": ORANGE, "severeStorms": CYAN, "volcanoes": RED, "floods": BLUE, "earthquakes": PURPLE,
          "landslides": BROWN, "drought": YELLOW, "dustHaze": BROWN, "seaLakeIce": CYAN, "snow": CYAN,
          "tempExtremes": RED, "waterColor": BLUE, "manmade": PURPLE}


class EonetFeed(Feed):
    name = "eonet"
    default_interval = 900.0
    default_stale = 21600.0
    description = "Open natural events: wildfires, storms, volcanoes (NASA EONET)"

    def fetch(self, areas: list[Area]) -> list[CotEvent]:
        events: dict[str, CotEvent] = {}
        for area in areas:
            min_lon, min_lat, max_lon, max_lat = bbox(area.lat, area.lon, area.radius_km)
            data = self.http.get_json(
                URL,
                # EONET bbox order: upper-left lon,lat then lower-right lon,lat
                {"status": "open", "bbox": f"{min_lon:.3f},{max_lat:.3f},{max_lon:.3f},{min_lat:.3f}"},
            )
            for e in data.get("events") or []:
                ev = self.to_event(e)
                if ev:
                    events[ev.uid] = ev
                if len(events) >= self.max_entities:
                    return list(events.values())
        return list(events.values())

    def to_event(self, event: dict) -> CotEvent | None:
        geoms = event.get("geometry") or []
        if not geoms or not event.get("id"):
            return None
        latest = geoms[-1]
        center = geometry_center(latest)
        if center is None:
            return None
        cats = ", ".join(c.get("title", "") for c in event.get("categories", []))
        remarks = [event.get("title"), cats]
        if latest.get("magnitudeValue") is not None:
            remarks.append(f"{latest['magnitudeValue']} {latest.get('magnitudeUnit', '')}".strip())
        if latest.get("date"):
            remarks.append(latest["date"])
        try:
            return CotEvent(
                uid=f"exerciser-eonet-{event['id']}",
                type="b-m-p-s-m",
                lat=center[0],
                lon=center[1],
                how="h-e",
                color=COLORS.get((event.get("categories") or [{}])[0].get("id"), ORANGE),
                callsign=event.get("title") or event["id"],
                remarks=" | ".join(r for r in remarks if r),
                stale_seconds=self.stale_seconds,
            )
        except ValueError:
            return None

"""Live traffic incidents from the TomTom Traffic Incident Details API (free API key).

Get a key at https://developer.tomtom.com and export it:  export TOMTOM_API_KEY=...
The key is read from the environment only and is redacted from all log and error output.
The free tier allows about 2,500 requests per day; the default (one 40 km request every
5 minutes) uses about 290 per day per area.
"""

from __future__ import annotations

import math
from datetime import datetime, timezone

from ..cot import CotEvent
from ..geo import AMBER, BLUE, CYAN, MAGENTA, ORANGE, PURPLE, RED, YELLOW, bbox
from .base import Area, Feed

URL = "https://api.tomtom.com/traffic/services/5/incidentDetails"
FIELDS = (
    "{incidents{type,geometry{type,coordinates},properties{id,iconCategory,magnitudeOfDelay,"
    "events{description,code,iconCategory},startTime,endTime,from,to,length,delay,roadNumbers}}}"
)
MAX_TILE_KM = 90.0  # the API limits each request's bounding box to roughly 10,000 km2

CATEGORIES = {
    0: "Incident", 1: "Accident", 2: "Fog", 3: "Dangerous conditions", 4: "Rain", 5: "Ice",
    6: "Traffic jam", 7: "Lane closed", 8: "Road closed", 9: "Road works", 10: "Wind",
    11: "Flooding", 14: "Broken-down vehicle",
}
# incident category -> marker colour (jams are coloured by delay severity instead)
CATEGORY_COLORS = {1: MAGENTA, 2: CYAN, 3: ORANGE, 4: BLUE, 5: CYAN, 7: ORANGE, 8: RED, 9: YELLOW,
                   10: CYAN, 11: BLUE, 14: PURPLE}
JAM_COLORS = {3: RED, 2: ORANGE, 1: AMBER}
# category -> short text tag (default label style): readable on every client, no icons or fonts needed
TAGS = {0: "ALERT", 1: "CRASH", 2: "FOG", 3: "HAZARD", 4: "RAIN", 5: "ICE", 6: "JAM", 7: "LANE", 8: "CLOSED",
        9: "WORKS", 10: "WIND", 11: "FLOOD", 14: "BROKEN"}
# category -> emoji (optional label style; needs a client font that can draw them)
EMOJI = {0: "\u26a0\ufe0f", 1: "\U0001F6A8", 2: "\U0001F32B\ufe0f", 3: "\u26a0\ufe0f", 4: "\U0001F327\ufe0f", 5: "\U0001F9CA",
         6: "\U0001F697", 7: "\U0001F6A7", 8: "\u26d4", 9: "\U0001F3D7\ufe0f", 10: "\U0001F4A8", 11: "\U0001F30A",
         14: "\U0001F6E0\ufe0f"}
MAGNITUDE = {0: "unknown", 1: "minor", 2: "moderate", 3: "major", 4: "closure/undefined"}


class TomTomTrafficFeed(Feed):
    name = "traffic"
    key_env = "TOMTOM_API_KEY"
    default_interval = 300.0
    default_stale = 900.0
    description = "Live traffic incidents: crashes, closures, jams, roadworks (TomTom)"

    def __init__(self, http, options=None):
        super().__init__(http, options)
        self.radius_km = float(self.options.get("radius_km", 40))
        self.min_magnitude = int(self.options.get("min_magnitude", 0))   # 0 = all, 2 = moderate and up
        # callsign style: "text" = "[JAM] I-275 +7min" (default), "emoji", or "none" = "Traffic jam I-275 +7min"
        self.label_style = str(self.options.get("label_style", "emoji" if self.options.get("emoji") else "text"))
        if self.label_style not in ("text", "emoji", "none"):
            raise ValueError("[feeds.traffic] label_style must be 'text', 'emoji' or 'none'")
        self.skip_categories = {int(c) for c in self.options.get("skip_categories", [])}
        self._signatures: dict[str, tuple] = {}  # uid -> direction-independent signature

    # -- request planning -------------------------------------------------------
    def tiles(self, area: Area) -> list[tuple[float, float, float, float]]:
        """Bounding boxes (min_lon, min_lat, max_lon, max_lat) covering the area, each within the API limit."""
        min_lon, min_lat, max_lon, max_lat = bbox(area.lat, area.lon, min(area.radius_km, self.radius_km))
        n = max(1, math.ceil(2 * min(area.radius_km, self.radius_km) / MAX_TILE_KM))
        dlon, dlat = (max_lon - min_lon) / n, (max_lat - min_lat) / n
        return [(min_lon + i * dlon, min_lat + j * dlat, min_lon + (i + 1) * dlon, min_lat + (j + 1) * dlat)
                for i in range(n) for j in range(n)]

    def fetch(self, areas: list[Area]) -> list[CotEvent]:
        events: dict[str, CotEvent] = {}
        for area in areas:
            for west, south, east, north in self.tiles(area):
                data = self.http.get_json(URL, {
                    "key": self.api_key,
                    "bbox": f"{west:.5f},{south:.5f},{east:.5f},{north:.5f}",
                    "fields": FIELDS,
                    "language": "en-GB",
                    "timeValidityFilter": "present",
                })
                for inc in data.get("incidents") or []:
                    ev = self.to_event(inc)
                    if ev:
                        events[ev.uid] = ev
        return self._merge_directions(list(events.values()), self._signatures)[: self.max_entities]

    @staticmethod
    def _merge_directions(events: list[CotEvent], signatures: dict[str, tuple]) -> list[CotEvent]:
        """Closures and roadworks are reported once per direction: keep one (smallest uid, so it is stable)."""
        best: dict[tuple, CotEvent] = {}
        for ev in events:
            sig = signatures.get(ev.uid, (ev.uid,))
            if sig not in best or ev.uid < best[sig].uid:
                best[sig] = ev
        return sorted(best.values(), key=lambda e: e.uid)

    # -- conversion -------------------------------------------------------------
    def to_event(self, inc: dict) -> CotEvent | None:
        props = inc.get("properties") or {}
        iid = props.get("id")
        coords = self._coords(inc.get("geometry"))
        if not iid or not coords:
            return None
        category = props.get("iconCategory", 0)
        magnitude = props.get("magnitudeOfDelay", 0)
        if category in self.skip_categories or magnitude < self.min_magnitude:
            return None
        lon, lat = coords[len(coords) // 2]  # middle vertex lies on the affected road
        roads = ", ".join(props.get("roadNumbers") or [])
        label = CATEGORIES.get(category, "Incident")
        delay = props.get("delay")
        where = roads or " \u2013 ".join(x for x in (props.get("from"), props.get("to")) if x)
        delay_txt = f" +{delay / 60:.0f}min" if isinstance(delay, (int, float)) and delay >= 60 else ""
        if self.label_style == "text":
            title = f"[{TAGS.get(category, TAGS[0])}] {where}{delay_txt}".strip()
        else:
            title = f"{label}: {where}" if where and not roads else " ".join(x for x in (label, where) if x)
            title += delay_txt
            if self.label_style == "emoji":
                title = f"{EMOJI.get(category, EMOJI[0])} {title}"
        descs = [e.get("description") for e in props.get("events") or [] if e.get("description")]
        parts = [", ".join(descs) or label]
        if props.get("from") or props.get("to"):
            parts.append(f"{props.get('from') or '?'} to {props.get('to') or '?'}")
        if props.get("length"):
            parts.append(f"{props['length'] / 1609.34:.1f} mi affected")
        parts.append(f"severity {MAGNITUDE.get(magnitude, magnitude)}")
        if props.get("endTime"):
            parts.append(f"until {props['endTime']}")
        stale = self.stale_seconds
        if props.get("endTime"):
            try:
                left = (datetime.fromisoformat(props["endTime"].replace("Z", "+00:00")) - datetime.now(timezone.utc)).total_seconds()
                stale = min(stale, max(left, 60.0))
            except ValueError:
                pass
        uid = f"exerciser-traffic-{iid}"
        self._signatures[uid] = (category, frozenset(x for x in (props.get("from"), props.get("to")) if x),
                                 round(lat, 2), round(lon, 2))  # ~1 km: opposite carriageways differ by more than 100 m
        try:
            color = JAM_COLORS.get(magnitude, AMBER) if category == 6 else CATEGORY_COLORS.get(category, ORANGE)
            return CotEvent(uid=uid, type="b-m-p-s-m", lat=lat, lon=lon, how="h-e", color=color,
                            callsign=title, remarks=" | ".join(parts), stale_seconds=stale)
        except ValueError:
            return None

    @staticmethod
    def _coords(geom: dict | None) -> list:
        if not geom:
            return []
        c = geom.get("coordinates")
        if geom.get("type") == "Point" and c:
            return [c]
        if geom.get("type") == "LineString" and c:
            return c
        if geom.get("type") == "MultiLineString" and c:
            return [pt for line in c for pt in line]
        return []

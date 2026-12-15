"""Live aircraft from the adsb.lol community ADS-B network (no API key)."""

from __future__ import annotations

from ..cot import UNKNOWN, CotEvent
from ..geo import FT_TO_M, KM_PER_NM, KNOTS_TO_MS
from .base import Area, Feed

URL = "https://api.adsb.lol/v2/point/{lat:.4f}/{lon:.4f}/{nm}"
MAX_NM = 250


class AdsbFeed(Feed):
    name = "adsb"
    default_interval = 15.0
    default_stale = 60.0
    description = "Live aircraft positions (ADS-B) from adsb.lol"

    def fetch(self, areas: list[Area]) -> list[CotEvent]:
        events: dict[str, CotEvent] = {}
        for area in areas:
            nm = int(min(MAX_NM, max(1, round(area.radius_km / KM_PER_NM))))
            data = self.http.get_json(URL.format(lat=area.lat, lon=area.lon, nm=nm))
            for ac in data.get("ac") or []:
                ev = self.to_event(ac)
                if ev:
                    events[ev.uid] = ev
                if len(events) >= self.max_entities:
                    return list(events.values())
        return list(events.values())

    def to_event(self, ac: dict) -> CotEvent | None:
        lat, lon, icao = ac.get("lat"), ac.get("lon"), ac.get("hex")
        if lat is None or lon is None or not icao:
            return None
        alt_ft = ac.get("alt_geom")
        if alt_ft is None and isinstance(ac.get("alt_baro"), (int, float)):
            alt_ft = ac["alt_baro"]
        hae = alt_ft * FT_TO_M if isinstance(alt_ft, (int, float)) else UNKNOWN
        callsign = (ac.get("flight") or "").strip() or ac.get("r") or icao.upper()
        rotorcraft = ac.get("category") == "A7"
        parts = [f"ICAO {icao.upper()}"]
        for label, key in (("reg", "r"), ("type", "t"), ("squawk", "squawk")):
            if ac.get(key):
                parts.append(f"{label} {ac[key]}")
        if ac.get("emergency") not in (None, "none"):
            parts.append(f"EMERGENCY {ac['emergency']}")
        if ac.get("alt_baro") == "ground":
            parts.append("on ground")
        gs = ac.get("gs")
        try:
            return CotEvent(
                uid=f"exerciser-adsb-{icao.lower()}",
                type="a-n-A-C-H" if rotorcraft else "a-n-A-C-F",
                lat=float(lat),
                lon=float(lon),
                hae=hae,
                ce=50.0,
                callsign=callsign,
                remarks=", ".join(parts),
                course=ac.get("track"),
                speed_ms=gs * KNOTS_TO_MS if isinstance(gs, (int, float)) else None,
                stale_seconds=self.stale_seconds,
            )
        except ValueError:
            return None

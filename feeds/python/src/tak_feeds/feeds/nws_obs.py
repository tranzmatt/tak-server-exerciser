"""Current conditions from nearby NWS observation stations (airports / weather stations)."""

from __future__ import annotations

import logging
from datetime import datetime, timedelta, timezone

from ..cot import CotEvent
from ..geo import GREEN, haversine_km
from .base import Area, Feed

log = logging.getLogger(__name__)
API = "https://api.weather.gov"
KMH_TO_KT = 0.539957
PA_TO_INHG = 0.0002953
M_TO_MI = 0.000621371
COMPASS = ["N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"]


def _val(props: dict, key: str):
    v = props.get(key)
    return v.get("value") if isinstance(v, dict) else None


def compass(deg: float) -> str:
    return COMPASS[int((deg % 360) / 22.5 + 0.5) % 16]


class NwsObsFeed(Feed):
    name = "nws_obs"
    default_interval = 600.0
    default_stale = 3600.0
    description = "Current conditions at nearby airports/stations (US National Weather Service)"

    def __init__(self, http, options=None):
        super().__init__(http, options)
        self.max_stations = int(self.options.get("max_stations", 15))
        self.max_age = timedelta(hours=float(self.options.get("max_age_hours", 3)))
        self._stations: dict[tuple, list] = {}  # rounded area -> [(id, name, lat, lon)]

    def _nearby_stations(self, area: Area) -> list:
        key = (round(area.lat, 1), round(area.lon, 1))
        if key not in self._stations:
            point = self.http.get_json(f"{API}/points/{area.lat:.4f},{area.lon:.4f}")
            url = point["properties"]["observationStations"]
            data = self.http.get_json(url, {"limit": 50})
            found = []
            for f in data.get("features") or []:
                try:
                    lon, lat = f["geometry"]["coordinates"][:2]
                    found.append((f["properties"]["stationIdentifier"], f["properties"].get("name", ""), lat, lon))
                except (KeyError, TypeError, ValueError):
                    continue
            self._stations[key] = found
        found = self._stations[key]
        near = sorted((haversine_km(area.lat, area.lon, s[2], s[3]), s) for s in found)
        return [s for d, s in near if d <= area.radius_km][: self.max_stations]

    def fetch(self, areas: list[Area]) -> list[CotEvent]:
        stations: dict[str, tuple] = {}
        for area in areas:
            try:
                for s in self._nearby_stations(area):
                    stations.setdefault(s[0], s)
            except Exception as exc:  # outside NWS coverage, or transient error
                log.warning("nws_obs: no stations for %s: %s", area.name, exc)
        events = []
        for sid, name, lat, lon in stations.values():
            try:
                obs = self.http.get_json(f"{API}/stations/{sid}/observations/latest")
            except Exception as exc:
                log.debug("nws_obs: %s unavailable: %s", sid, exc)
                continue
            ev = self.to_event(sid, name, lat, lon, obs.get("properties") or {})
            if ev:
                events.append(ev)
        return events[: self.max_entities]

    def to_event(self, sid: str, name: str, lat: float, lon: float, p: dict, now: datetime | None = None) -> CotEvent | None:
        now = now or datetime.now(timezone.utc)
        try:
            ts = datetime.fromisoformat(p["timestamp"])
        except (KeyError, ValueError, TypeError):
            return None
        if now - ts > self.max_age:
            return None
        temp_c, wind, wdir = _val(p, "temperature"), _val(p, "windSpeed"), _val(p, "windDirection")
        gust, pres, rh, vis = _val(p, "windGust"), _val(p, "barometricPressure"), _val(p, "relativeHumidity"), _val(p, "visibility")
        parts, title = [], [sid]
        if temp_c is not None:
            title.append(f"{temp_c * 9 / 5 + 32:.0f}°F")
            parts.append(f"{temp_c:.1f}°C / {temp_c * 9 / 5 + 32:.0f}°F")
        if wind is not None:
            kt = wind * KMH_TO_KT
            w = "calm" if kt < 1 else f"{compass(wdir) + ' ' if wdir is not None else ''}{kt:.0f}kt"
            if gust is not None:
                w += f" g{gust * KMH_TO_KT:.0f}"
            title.append(w)
            parts.append(f"wind {w}")
        if p.get("textDescription"):
            parts.insert(0, p["textDescription"])
        if pres is not None:
            parts.append(f"{pres * PA_TO_INHG:.2f} inHg")
        if rh is not None:
            parts.append(f"RH {rh:.0f}%")
        if vis is not None:
            parts.append(f"vis {vis * M_TO_MI:.0f} mi")
        parts.append(f"{name} @ {ts.strftime('%H:%MZ')}")
        hae = _val(p, "elevation")
        try:
            return CotEvent(
                uid=f"exerciser-obs-{sid}", type="b-m-p-s-m", lat=lat, lon=lon,
                hae=hae if hae is not None else 9999999.0, how="h-e", color=GREEN,
                callsign=" ".join(title), remarks=" | ".join(parts), stale_seconds=self.stale_seconds,
            )
        except ValueError:
            return None

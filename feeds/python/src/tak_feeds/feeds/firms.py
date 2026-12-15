"""Satellite fire hotspots from NASA FIRMS (free MAP_KEY in $FIRMS_MAP_KEY)."""

from __future__ import annotations

import csv
import io

from ..cot import CotEvent
from ..geo import ORANGE, RED, bbox
from .base import Area, Feed

URL = "https://firms.modaps.eosdis.nasa.gov/api/area/csv/{key}/{source}/{west:.4f},{south:.4f},{east:.4f},{north:.4f}/{days}"
RANK = {"low": 0, "nominal": 1, "high": 2}


def confidence_rank(value: str) -> int:
    """VIIRS gives l/n/h, MODIS gives 0-100."""
    v = (value or "").strip().lower()
    if v in ("l", "low"):
        return 0
    if v in ("n", "nominal"):
        return 1
    if v in ("h", "high"):
        return 2
    try:
        pct = float(v)
    except ValueError:
        return 1
    return 2 if pct >= 80 else 1 if pct >= 30 else 0


class FirmsFeed(Feed):
    name = "firms"
    key_env = "FIRMS_MAP_KEY"
    default_interval = 1800.0
    default_stale = 10800.0
    description = "Satellite fire hotspots (NASA FIRMS VIIRS/MODIS)"

    def __init__(self, http, options=None):
        super().__init__(http, options)
        self.sources = [str(s) for s in self.options.get("sources", ["VIIRS_SNPP_NRT", "VIIRS_NOAA20_NRT"])]
        self.days = max(1, min(5, int(self.options.get("day_range", 1))))
        self.min_confidence = RANK.get(str(self.options.get("min_confidence", "nominal")).lower(), 1)

    def fetch(self, areas: list[Area]) -> list[CotEvent]:
        events: dict[str, tuple[float, CotEvent]] = {}
        ok, last_exc = 0, None
        for area in areas:
            w, s, e, n = bbox(area.lat, area.lon, area.radius_km)
            for source in self.sources:
                url = URL.format(key=self.api_key, source=source, west=w, south=s, east=e, north=n, days=self.days)
                try:
                    text = self.http.get_text(url)
                    rows = self._rows(text)
                except Exception as exc:
                    last_exc = exc
                    continue
                ok += 1
                for row in rows:
                    parsed = self.to_event(row, source)
                    if parsed:
                        events[parsed[1].uid] = parsed
        if not ok and last_exc:
            raise last_exc
        ranked = sorted(events.values(), key=lambda t: t[0], reverse=True)  # strongest fires first
        return [ev for _, ev in ranked[: self.max_entities]]

    @staticmethod
    def _rows(text: str) -> list[dict]:
        if not text.lstrip().lower().startswith("latitude"):
            raise ValueError(f"FIRMS returned no data: {text.strip()[:120]!r}")  # e.g. invalid key / rate limit
        return list(csv.DictReader(io.StringIO(text)))

    def to_event(self, row: dict, source: str) -> tuple[float, CotEvent] | None:
        try:
            lat, lon = float(row["latitude"]), float(row["longitude"])
            frp = float(row.get("frp") or 0)
        except (KeyError, ValueError):
            return None
        conf = row.get("confidence", "")
        if confidence_rank(conf) < self.min_confidence:
            return None
        when = f"{row.get('acq_date', '?')} {str(row.get('acq_time', '')).zfill(4)[:2]}:{str(row.get('acq_time', '')).zfill(4)[2:]} UTC"
        bright = row.get("bright_ti4") or row.get("brightness") or ""
        parts = [f"FRP {frp:.1f} MW", f"confidence {conf}", row.get("satellite") or source, when,
                 {"D": "day", "N": "night"}.get(row.get("daynight", ""), "")]
        if bright:
            parts.insert(2, f"{float(bright):.0f} K")
        uid = f"exerciser-firms-{lat:.4f}_{lon:.4f}_{row.get('acq_date', '')}_{row.get('acq_time', '')}_{row.get('satellite', source)}"
        try:
            ev = CotEvent(uid=uid, type="b-m-p-s-m", lat=lat, lon=lon, how="m-g", color=RED if frp >= 50 else ORANGE,
                          callsign=f"Fire hotspot {frp:.0f} MW",
                          remarks=" | ".join(p for p in parts if p), stale_seconds=self.stale_seconds)
        except ValueError:
            return None
        return frp, ev

"""Where the exerciser is centered: a fixed point, gpsd, or a TAK user.

Sources read ``Location.lat/lon`` before each poll. When the center moves
far enough, ``Location.version`` increases so sources that cache things
around the center (simulated road traffic) know to rebuild.
"""

from __future__ import annotations

import asyncio
import logging
import xml.etree.ElementTree as ET

from .gps import parse_hostport, read_fix
from .sim import distance_m

log = logging.getLogger("tak_traffic_sim")


class Location:
    """The shared center point."""

    def __init__(self, lat: float | None = None, lon: float | None = None,
                 recenter_m: float = 1000.0) -> None:
        self.lat = lat
        self.lon = lon
        self.recenter_m = recenter_m
        self.version = 0 if lat is None else 1
        self._anchor = (lat, lon) if lat is not None else None
        self.ready = asyncio.Event()
        if lat is not None:
            self.ready.set()

    @property
    def known(self) -> bool:
        return self.lat is not None

    def update(self, lat: float, lon: float, source: str = "") -> bool:
        """Set a new position. Returns True if it moved enough to re-center."""
        self.lat, self.lon = lat, lon
        moved = (
            self._anchor is None
            or distance_m(lat, lon, *self._anchor) >= self.recenter_m
        )
        if moved:
            self._anchor = (lat, lon)
            self.version += 1
            log.info("Center %s %.5f, %.5f%s", "set to" if self.version == 1 else "moved to",
                     lat, lon, f" ({source})" if source else "")
        self.ready.set()
        return moved


async def gpsd_task(location: Location, spec: str, interval: float = 30.0) -> None:
    """Keep ``location`` updated from gpsd. Retries if gpsd is unavailable."""
    host, port = parse_hostport(spec)
    while True:
        try:
            lat, lon, _ = await asyncio.to_thread(read_fix, host, port, 20.0)
            location.update(lat, lon, f"gpsd {host}:{port}")
        except (OSError, TimeoutError, ValueError) as exc:
            log.warning("gpsd %s:%d: %s", host, port, exc)
        await asyncio.sleep(interval)


def position_of(cot: bytes, who: str) -> tuple[float, float] | None:
    """If this CoT event is ``who`` (callsign or UID, case-insensitive), return its position."""
    try:
        event = ET.fromstring(cot)
    except ET.ParseError:
        return None
    if event.tag != "event" or event.get("type", "").startswith("t-"):
        return None
    contact = event.find("detail/contact")
    callsign = contact.get("callsign", "") if contact is not None else ""
    who = who.lower()
    if who not in (callsign.lower(), event.get("uid", "").lower()):
        return None
    point = event.find("point")
    if point is None:
        return None
    try:
        lat, lon = float(point.get("lat")), float(point.get("lon"))
    except (TypeError, ValueError):
        return None
    if lat == 0 and lon == 0:
        return None
    return lat, lon


async def follow_task(location: Location, rx_queue: asyncio.Queue, who: str) -> None:
    """Center on a TAK user by watching their position reports from the server."""
    log.info("Waiting for a position report from %r...", who)
    while True:
        data = await rx_queue.get()
        if isinstance(data, (bytes, str)):
            raw = data.encode() if isinstance(data, str) else data
            pos = position_of(raw, who)
            if pos:
                location.update(*pos, f"following {who}")

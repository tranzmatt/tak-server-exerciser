"""Live ships from AIS via the aisstream.io WebSocket (free API key in $AISSTREAM_API_KEY).

A streaming feed: the connection stays open and ships appear as they transmit. The bounding
boxes follow the exerciser's areas (including a moving GPS area) by re-subscribing when the
area has moved far enough. Static data (name, type, destination) arrives separately and is
merged into later position reports.
"""

from __future__ import annotations

import json
import logging
import time

from ..cot import CotEvent
from ..geo import KNOTS_TO_MS, bbox, haversine_km
from ..ws import WebSocketClient, WebSocketError
from .base import StreamContext, StreamFeed

log = logging.getLogger(__name__)
URL = "wss://stream.aisstream.io/v0/stream"
POSITION_TYPES = ("PositionReport", "StandardClassBPositionReport", "ExtendedClassBPositionReport")
NAV_STATUS = {0: "under way (engine)", 1: "at anchor", 2: "not under command", 3: "restricted manoeuvrability",
              4: "constrained by draught", 5: "moored", 6: "aground", 7: "fishing", 8: "under way (sailing)",
              11: "towing astern", 12: "pushing/towing alongside", 14: "AIS-SART active"}


def ship_type_name(t: int | None) -> str:
    if t is None:
        return "unknown"
    groups = {30: "fishing", 31: "towing", 32: "towing (large)", 33: "dredging", 34: "diving ops", 35: "military",
              36: "sailing", 37: "pleasure craft", 50: "pilot vessel", 51: "search and rescue", 52: "tug",
              53: "port tender", 55: "law enforcement"}
    if t in groups:
        return groups[t]
    return {6: "passenger", 7: "cargo", 8: "tanker"}.get(t // 10, "other") if t >= 60 else "other"


class AisFeed(StreamFeed):
    name = "ais"
    key_env = "AISSTREAM_API_KEY"
    description = "Live ships (AIS) from aisstream.io"
    default_stale = 900.0

    def __init__(self, http, options=None):
        super().__init__(http, options)
        self.url = str(self.options.get("url", URL))
        self.radius_km = float(self.options.get("radius_km", 60))
        self.min_update = float(self.options.get("min_update_seconds", 15))
        self.connect_timeout = float(self.options.get("connect_timeout", 30))
        self._static: dict[int, dict] = {}
        self._last_sent: dict[int, float] = {}
        self._subscribed: list[tuple[float, float]] = []  # centres we subscribed around

    # -- subscription -----------------------------------------------------------
    def boxes(self, areas) -> list:
        out = []
        for a in areas:
            w, s, e, n = bbox(a.lat, a.lon, min(a.radius_km, self.radius_km))
            out.append([[s, w], [n, e]])
        return out

    def _subscribe(self, ws: WebSocketClient, areas) -> None:
        ws.send_text(json.dumps({
            "APIKey": self.api_key,
            "BoundingBoxes": self.boxes(areas),
            "FilterMessageTypes": [*POSITION_TYPES, "ShipStaticData"],
        }))
        self._subscribed = [(a.lat, a.lon) for a in areas]

    def _moved(self, areas) -> bool:
        if len(areas) != len(self._subscribed):
            return True
        return any(haversine_km(a.lat, a.lon, *old) > self.radius_km * 0.25
                   for a, old in zip(areas, self._subscribed))

    # -- main loop ----------------------------------------------------------------
    def run(self, ctx: StreamContext) -> None:
        backoff = 2.0
        while not ctx.stop.is_set():
            areas = ctx.areas()
            if not areas:
                ctx.stop.wait(5)
                continue
            ws = WebSocketClient(self.url, connect_timeout=self.connect_timeout)  # aisstream can take 10 s to answer
            try:
                ws.connect()
                self._subscribe(ws, areas)
                log.info("ais: connected, subscribed to %d box(es)", len(areas))
                backoff, received = 2.0, 0
                checked = time.monotonic()
                while not ctx.stop.is_set():
                    try:
                        raw = ws.recv(timeout=2.0)
                    except TimeoutError:
                        raw = None
                    # Busy water may never be quiet, so the check also runs on the clock while messages keep coming.
                    if raw is None or time.monotonic() - checked >= 2.0:
                        checked = time.monotonic()
                        current = ctx.areas()
                        if current and self._moved(current):
                            self._subscribe(ws, current)
                            log.info("ais: area moved, resubscribed")
                    if raw is None:
                        continue
                    msg = json.loads(raw)
                    if "error" in msg:
                        raise WebSocketError(f"aisstream error: {msg['error']}")
                    ev = self.handle(msg)
                    if ev:
                        ctx.emit([ev])
            except (OSError, ValueError, WebSocketError) as exc:
                if not ctx.stop.is_set():
                    log.warning("ais: %s; reconnecting in %.0fs", exc, backoff)
                    ctx.stop.wait(backoff)
                    backoff = min(backoff * 2, 60.0)
            finally:
                ws.close()

    # -- message handling ----------------------------------------------------------
    def handle(self, msg: dict, now: float | None = None) -> CotEvent | None:
        kind = msg.get("MessageType")
        meta = msg.get("MetaData") or {}
        body = (msg.get("Message") or {}).get(kind) or {}
        try:
            mmsi = int(meta.get("MMSI") or body.get("UserID"))
        except (TypeError, ValueError):
            return None
        if kind == "ShipStaticData":
            self._static[mmsi] = {"name": (body.get("Name") or "").strip(), "type": body.get("Type"),
                                  "dest": (body.get("Destination") or "").strip(), "call": (body.get("CallSign") or "").strip(),
                                  "imo": body.get("ImoNumber"), "dim": body.get("Dimension") or {}}
            return None
        if kind not in POSITION_TYPES:
            return None
        return self._position_event(mmsi, meta, body, time.monotonic() if now is None else now)

    def _position_event(self, mmsi: int, meta: dict, body: dict, now: float) -> CotEvent | None:
        lat = meta.get("latitude", body.get("Latitude"))
        lon = meta.get("longitude", body.get("Longitude"))
        if lat is None or lon is None or abs(lat) > 90 or abs(lon) > 180:   # 91 / 181 mean "not available"
            return None
        if now - self._last_sent.get(mmsi, -1e9) < self.min_update:
            return None
        self._last_sent[mmsi] = now
        st = self._static.get(mmsi, {})
        name = (meta.get("ShipName") or "").strip() or st.get("name") or ""
        sog, cog, hdg = body.get("Sog"), body.get("Cog"), body.get("TrueHeading")
        sog = sog if isinstance(sog, (int, float)) and sog < 102.3 else None
        cog = cog if isinstance(cog, (int, float)) and cog < 360 else (hdg if isinstance(hdg, (int, float)) and hdg < 360 else None)
        stype = st.get("type")
        parts = [f"MMSI {mmsi}", ship_type_name(stype)]
        if st.get("call"):
            parts.append(f"call {st['call']}")
        if st.get("imo"):
            parts.append(f"IMO {st['imo']}")
        status = NAV_STATUS.get(body.get("NavigationalStatus"))
        if status:
            parts.append(status)
        if sog is not None:
            parts.append(f"{sog:.1f} kt")
        if st.get("dest"):
            parts.append(f"to {st['dest']}")
        dim = st.get("dim") or {}
        length = (dim.get("A") or 0) + (dim.get("B") or 0)
        if length:
            parts.append(f"{length} m")
        try:
            # a-n-S-X-M draws as a ship in ATAK and TAKX; a-n-S-X and a-n-S-C-M are plain blocks. The ship type
            # (tug, cargo, pleasure craft ...) is in the remarks.
            return CotEvent(
                uid=f"exerciser-ais-{mmsi}", type="a-n-S-X-M",
                lat=float(lat), lon=float(lon), ce=30.0, how="m-g",
                callsign=name or str(mmsi), remarks=" | ".join(parts), course=cog,
                speed_ms=sog * KNOTS_TO_MS if sog is not None else None, stale_seconds=self.stale_seconds)
        except ValueError:
            return None

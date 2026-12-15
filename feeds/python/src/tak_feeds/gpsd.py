"""gpsd client: tracks the latest GPS fix so the exerciser can follow a real position."""

from __future__ import annotations

import json
import logging
import socket
import threading
import time
from dataclasses import dataclass

log = logging.getLogger(__name__)


@dataclass(frozen=True)
class Fix:
    lat: float
    lon: float
    hae: float | None = None       # metres above ellipsoid
    speed_ms: float | None = None
    track: float | None = None     # degrees true
    received: float = 0.0          # time.monotonic() when parsed


def parse_tpv(msg: dict, now: float | None = None) -> Fix | None:
    """Turn a gpsd TPV report into a Fix, or None if it has no usable 2D/3D fix."""
    if msg.get("class") != "TPV" or msg.get("mode", 0) < 2:
        return None
    lat, lon = msg.get("lat"), msg.get("lon")
    if lat is None or lon is None or not -90 <= lat <= 90 or not -180 <= lon <= 180:
        return None
    return Fix(
        lat=float(lat),
        lon=float(lon),
        hae=msg.get("altHAE", msg.get("alt")),
        speed_ms=msg.get("speed"),
        track=msg.get("track"),
        received=time.monotonic() if now is None else now,
    )


class GpsdClient:
    """Background reader of a gpsd JSON stream (default port 2947) with auto-reconnect."""

    def __init__(self, host: str = "127.0.0.1", port: int = 2947, max_age: float = 60.0):
        self.host, self.port, self.max_age = host, port, max_age
        self._fix: Fix | None = None
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._have_fix = threading.Event()
        self._thread: threading.Thread | None = None

    @property
    def fix(self) -> Fix | None:
        """Latest fix, or None if there is none or it is older than max_age seconds."""
        with self._lock:
            f = self._fix
        if f is None or time.monotonic() - f.received > self.max_age:
            return None
        return f

    def start(self) -> None:
        self._thread = threading.Thread(target=self._run, daemon=True, name="gpsd")
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()

    def wait_for_fix(self, timeout: float) -> bool:
        return self._have_fix.wait(timeout)

    def _run(self) -> None:
        backoff = 1.0
        while not self._stop.is_set():
            try:
                with socket.create_connection((self.host, self.port), timeout=5) as sock:
                    sock.settimeout(30)  # gpsd reports about once a second
                    sock.sendall(b'?WATCH={"enable":true,"json":true};\n')
                    log.info("gpsd connected at %s:%s", self.host, self.port)
                    backoff = 1.0
                    for line in sock.makefile("r", encoding="utf-8", errors="replace"):
                        if self._stop.is_set():
                            return
                        try:
                            fix = parse_tpv(json.loads(line))
                        except ValueError:
                            continue
                        if fix:
                            with self._lock:
                                first = self._fix is None
                                self._fix = fix
                            self._have_fix.set()
                            if first:
                                log.info("gpsd first fix: %.5f, %.5f", fix.lat, fix.lon)
                    log.warning("gpsd closed the connection")
            except OSError as exc:
                log.warning("gpsd unavailable (%s); retrying in %.0fs", exc, backoff)
            self._stop.wait(backoff)
            backoff = min(backoff * 2, 30.0)

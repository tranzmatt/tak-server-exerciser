"""Get a position fix from gpsd (no extra dependencies)."""

from __future__ import annotations

import json
import socket
import time

DEFAULT_GPSD_PORT = 2947


def parse_hostport(spec: str | None) -> tuple[str, int]:
    """Parse ``host``, ``host:port`` or ``""`` (localhost) into a tuple."""
    spec = (spec or "").strip()
    if not spec:
        return "localhost", DEFAULT_GPSD_PORT
    if spec.startswith("["):  # [ipv6]:port
        host, _, rest = spec[1:].partition("]")
        return host, int(rest.lstrip(":") or DEFAULT_GPSD_PORT)
    if spec.count(":") == 1:
        host, port = spec.split(":")
        return host or "localhost", int(port)
    return spec, DEFAULT_GPSD_PORT


def read_fix(host: str = "localhost", port: int = DEFAULT_GPSD_PORT,
             timeout: float = 15.0) -> tuple[float, float, float | None]:
    """Return ``(lat, lon, alt)`` from the first 2D/3D fix gpsd reports.

    Raises ``TimeoutError`` if no fix arrives in ``timeout`` seconds, and
    ``OSError`` if gpsd can't be reached.
    """
    deadline = time.monotonic() + timeout
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.sendall(b'?WATCH={"enable":true,"json":true};\n')
        buf = b""
        while time.monotonic() < deadline:
            sock.settimeout(max(0.1, deadline - time.monotonic()))
            try:
                chunk = sock.recv(65536)
            except socket.timeout:
                break
            if not chunk:
                break
            buf += chunk
            *lines, buf = buf.split(b"\n")
            for line in lines:
                try:
                    msg = json.loads(line)
                except ValueError:
                    continue
                if (
                    msg.get("class") == "TPV"
                    and msg.get("mode", 0) >= 2
                    and "lat" in msg
                    and "lon" in msg
                ):
                    alt = msg.get("altHAE", msg.get("alt"))
                    return float(msg["lat"]), float(msg["lon"]), alt
    raise TimeoutError(f"no GPS fix from gpsd at {host}:{port} within {timeout:.0f}s")

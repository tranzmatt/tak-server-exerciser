"""ADS-B aircraft from a local decoder or adsb.lol, as CoT.

Both sources use the same JSON aircraft format:

* a local readsb / dump1090-fa / tar1090 decoder fed by your RTL-SDR, which
  serves ``aircraft.json`` (list under ``"aircraft"``), and
* the free adsb.lol API, ``/v2/point/{lat}/{lon}/{radius_nm}`` (list under
  ``"ac"``), for coverage beyond your antenna.
"""

from __future__ import annotations

import json
import xml.etree.ElementTree as ET
from datetime import datetime, timezone

from .sim import cot_time, distance_m

ADSB_LOL_URL = "https://api.adsb.lol/v2/point/{lat:.4f}/{lon:.4f}/{nm:.0f}"
FT_TO_M = 0.3048
KT_TO_MS = 0.514444
M_PER_NM = 1852.0
EMERGENCY_SQUAWKS = {"7500": "HIJACK", "7600": "RADIO FAILURE", "7700": "EMERGENCY"}


def parse_aircraft(data: bytes | str | dict) -> list[dict]:
    """Return the aircraft list from readsb/dump1090 or adsb.lol JSON."""
    doc = data if isinstance(data, dict) else json.loads(data)
    return list(doc.get("aircraft") or doc.get("ac") or [])


def cot_type_for(ac: dict) -> str:
    cat = (ac.get("category") or "").upper()
    if ac.get("alt_baro") == "ground" and cat in ("C1", "C2"):
        return "a-n-G-E-V"  # airport surface vehicle
    if cat == "A7":
        return "a-n-A-C-H"  # rotorcraft
    if cat == "B6":
        return "a-n-A-M-F-Q"  # UAV
    if cat in ("B1", "B2", "B4"):
        return "a-n-A-C"  # glider / balloon / ultralight
    return "a-n-A-C-F"  # civil fixed wing


def aircraft_to_cot(ac: dict, *, stale_seconds: float = 60.0, source: str = "ADS-B",
                    now: datetime | None = None) -> bytes | None:
    """CoT for one aircraft, or None if it has no usable position."""
    lat, lon = ac.get("lat"), ac.get("lon")
    hex_id = (ac.get("hex") or "").strip().lower()
    if lat is None or lon is None or not hex_id:
        return None
    now = now or datetime.now(timezone.utc)
    ts = cot_time(now=now)

    on_ground = ac.get("alt_baro") == "ground"
    alt_ft = ac.get("alt_geom")
    if not isinstance(alt_ft, (int, float)):
        alt_ft = ac.get("alt_baro") if isinstance(ac.get("alt_baro"), (int, float)) else None
    hae = f"{alt_ft * FT_TO_M:.1f}" if alt_ft is not None else ("0.0" if on_ground else "9999999.0")

    flight = (ac.get("flight") or "").strip()
    reg = (ac.get("r") or "").strip()
    callsign = flight or reg or hex_id.upper().lstrip("~")
    squawk = str(ac.get("squawk") or "")

    event = ET.Element("event", {
        "version": "2.0",
        "uid": f"ICAO-{hex_id.lstrip('~')}",
        "type": cot_type_for(ac),
        "how": "m-g",
        "time": ts,
        "start": ts,
        "stale": cot_time(stale_seconds, now=now),
    })
    ET.SubElement(event, "point", {
        "lat": f"{lat:.6f}", "lon": f"{lon:.6f}", "hae": hae, "ce": "50.0", "le": "50.0",
    })
    detail = ET.SubElement(event, "detail")
    ET.SubElement(detail, "contact", {"callsign": callsign})
    track, gs = ac.get("track"), ac.get("gs")
    if track is not None or gs is not None:
        ET.SubElement(detail, "track", {
            "course": f"{float(track or 0):.1f}",
            "speed": f"{float(gs or 0) * KT_TO_MS:.1f}",
        })
    parts = []
    if squawk in EMERGENCY_SQUAWKS:
        parts.append(f"SQUAWK {squawk} {EMERGENCY_SQUAWKS[squawk]}")
    if flight:
        parts.append(f"Flight {flight}")
    if reg:
        parts.append(f"Reg {reg}")
    if ac.get("t"):
        parts.append(f"Type {ac['t']}")
    parts.append(f"ICAO {hex_id.upper()}")
    if isinstance(ac.get("alt_baro"), (int, float)):
        parts.append(f"{ac['alt_baro']} ft")
    elif on_ground:
        parts.append("on ground")
    if gs is not None:
        parts.append(f"{float(gs):.0f} kt")
    if squawk and squawk not in EMERGENCY_SQUAWKS:
        parts.append(f"squawk {squawk}")
    remarks = ET.SubElement(detail, "remarks")
    remarks.text = ", ".join(parts) + f" ({source})"
    return ET.tostring(event)


def select_aircraft(aircraft: list[dict], *, center: tuple[float, float] | None,
                    radius_m: float, max_seen: float = 60.0) -> list[dict]:
    """Keep aircraft with a recent position inside the radius."""
    out = []
    for ac in aircraft:
        if ac.get("lat") is None or ac.get("lon") is None:
            continue
        if ac.get("seen_pos", 0) > max_seen:
            continue
        if center and radius_m and distance_m(ac["lat"], ac["lon"], *center) > radius_m:
            continue
        out.append(ac)
    return out


def adsb_lol_url(lat: float, lon: float, radius_m: float) -> str:
    nm = max(1, min(250, radius_m / M_PER_NM))  # adsb.lol allows up to 250 nm
    return ADSB_LOL_URL.format(lat=lat, lon=lon, nm=nm)

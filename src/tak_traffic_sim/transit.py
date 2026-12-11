"""Gateway: live transit vehicle positions (GTFS-Realtime) to a TAK Server.

Many transit agencies publish where their buses and trains are, every few
seconds, in the GTFS-Realtime format. This polls such a feed and sends each
vehicle to the TAK Server as a CoT position, with route names taken from the
agency's static GTFS schedule when available.
"""

from __future__ import annotations

import argparse
import asyncio
import csv
import hashlib
import io
import logging
import sys
import time
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from configparser import SectionProxy
from dataclasses import dataclass
from datetime import datetime, timezone

from google.transit import gtfs_realtime_pb2

from . import __version__
from .cli import (add_connection_args, apply_pref_package, enroll, load_config, log,
                  pytak, run_worker)
from .gps import parse_hostport, read_fix
from .roads import default_cache_dir
from .sim import cot_time, distance_m

SECTION = "tak_transit"
USER_AGENT = "tak-transit (+https://github.com/tranzmatt/tak-server-exerciser)"


@dataclass(frozen=True)
class Agency:
    name: str  # short name used in callsigns
    feed: str  # GTFS-RT vehicle positions URL
    static: str = ""  # GTFS static schedule .zip (route names)
    description: str = ""


AGENCIES = {
    "harford": Agency(
        name="LINK",
        feed="https://passio3.com/harford/passioTransit/gtfs/realtime/vehiclePositions",
        static="https://passio3.com/harford/passioTransit/gtfs/google_transit.zip",
        description="Harford Transit LINK, Harford County MD (Aberdeen, Bel Air, Havre de Grace)",
    ),
}

TRANSIT_DEFAULTS = {
    "interval": "15",
    "stale": "120",
    "max_age": "600",
    "cot_type": "a-n-G-E-V-C",
    "radius": "0",
}


@dataclass
class VehicleFix:
    vehicle_id: str
    label: str
    route_id: str
    trip_id: str
    lat: float
    lon: float
    bearing: float | None
    speed: float | None  # m/s
    timestamp: int  # unix seconds, 0 if unknown


def http_get(url: str, timeout: float = 30.0) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def parse_vehicle_positions(data: bytes) -> list[VehicleFix]:
    """Decode a GTFS-RT feed and return the vehicles that have a position."""
    feed = gtfs_realtime_pb2.FeedMessage()
    feed.ParseFromString(data)
    header_ts = feed.header.timestamp if feed.header.HasField("timestamp") else 0
    fixes = []
    for entity in feed.entity:
        if entity.is_deleted or not entity.HasField("vehicle"):
            continue
        vp = entity.vehicle
        if not vp.HasField("position"):
            continue
        pos = vp.position
        if pos.latitude == 0 and pos.longitude == 0:
            continue
        desc = vp.vehicle
        vid = desc.id or desc.label or entity.id
        fixes.append(VehicleFix(
            vehicle_id=vid,
            label=desc.label or desc.id or entity.id,
            route_id=vp.trip.route_id,
            trip_id=vp.trip.trip_id,
            lat=pos.latitude,
            lon=pos.longitude,
            bearing=pos.bearing if pos.HasField("bearing") else None,
            speed=pos.speed if pos.HasField("speed") else None,
            timestamp=vp.timestamp or header_ts,
        ))
    return fixes


def load_route_names(zip_bytes: bytes) -> dict[str, str]:
    """Map route_id to a display name from a static GTFS zip's routes.txt."""
    with zipfile.ZipFile(io.BytesIO(zip_bytes)) as zf:
        name = next((n for n in zf.namelist() if n.rsplit("/", 1)[-1] == "routes.txt"), None)
        if not name:
            return {}
        text = zf.read(name).decode("utf-8-sig")
    names = {}
    for row in csv.DictReader(io.StringIO(text)):
        rid = row.get("route_id", "")
        names[rid] = (row.get("route_short_name") or row.get("route_long_name") or rid).strip()
    return names


def fetch_route_names(url: str, max_age_s: float = 86400) -> dict[str, str]:
    """Download (or reuse a cached copy of) the static GTFS and read route names."""
    cache = default_cache_dir() / f"gtfs-{hashlib.sha256(url.encode()).hexdigest()[:16]}.zip"
    if cache.exists() and time.time() - cache.stat().st_mtime < max_age_s:
        data = cache.read_bytes()
    else:
        log.info("Downloading GTFS schedule for route names: %s", url)
        data = http_get(url, timeout=60)
        cache.parent.mkdir(parents=True, exist_ok=True)
        cache.write_bytes(data)
    return load_route_names(data)


def fix_to_cot(fix: VehicleFix, *, agency: str, uid_prefix: str, cot_type: str,
               stale_seconds: float, route_names: dict[str, str],
               now: datetime | None = None) -> bytes:
    now = now or datetime.now(timezone.utc)
    ts = cot_time(now=now)
    route = route_names.get(fix.route_id, fix.route_id)
    callsign = f"{agency} {route} #{fix.label}" if route else f"{agency} #{fix.label}"
    event = ET.Element("event", {
        "version": "2.0",
        "uid": f"{uid_prefix}-{fix.vehicle_id}",
        "type": cot_type,
        "how": "m-g",
        "time": ts,
        "start": ts,
        "stale": cot_time(stale_seconds, now=now),
    })
    ET.SubElement(event, "point", {
        "lat": f"{fix.lat:.6f}", "lon": f"{fix.lon:.6f}",
        "hae": "9999999.0", "ce": "20.0", "le": "9999999.0",
    })
    detail = ET.SubElement(event, "detail")
    ET.SubElement(detail, "contact", {"callsign": callsign})
    if fix.bearing is not None or fix.speed is not None:
        ET.SubElement(detail, "track", {
            "course": f"{(fix.bearing or 0.0) % 360:.1f}",
            "speed": f"{fix.speed or 0.0:.1f}",
        })
    parts = [f"{agency} vehicle {fix.label}"]
    if route:
        parts.append(f"route {route}")
    if fix.timestamp:
        age = max(0, int(now.timestamp()) - fix.timestamp)
        parts.append(f"reported {age}s ago")
    remarks = ET.SubElement(detail, "remarks")
    remarks.text = ", ".join(parts) + " (GTFS-Realtime via tak-transit)"
    return ET.tostring(event)


def select_fixes(fixes: list[VehicleFix], *, now: float, max_age: float,
                 center: tuple[float, float] | None, radius_m: float) -> list[VehicleFix]:
    """Drop stale reports and, if a center is set, vehicles outside the radius."""
    out = []
    for f in fixes:
        if max_age and f.timestamp and now - f.timestamp > max_age:
            continue
        if center and radius_m and distance_m(f.lat, f.lon, *center) > radius_m:
            continue
        out.append(f)
    return out


class TransitWorker(pytak.QueueWorker):
    """Polls the GTFS-RT feed and queues one CoT event per vehicle."""

    def __init__(self, queue, config: SectionProxy, *, agency: str, feed_url: str,
                 route_names: dict[str, str], center: tuple[float, float] | None) -> None:
        super().__init__(queue, config)
        self.agency = agency
        self.feed_url = feed_url
        self.route_names = route_names
        self.center = center
        self.interval = float(config["interval"])
        self.stale = float(config["stale"])
        self.max_age = float(config["max_age"])
        self.radius = float(config["radius"])
        self.cot_type = config["cot_type"]
        self.uid_prefix = config.get("uid_prefix") or f"TRANSIT-{agency.upper()}"

    async def handle_data(self, data: bytes) -> None:
        await self.put_queue(data)

    async def poll_once(self) -> int:
        raw = await asyncio.to_thread(http_get, self.feed_url)
        fixes = select_fixes(
            parse_vehicle_positions(raw), now=time.time(), max_age=self.max_age,
            center=self.center, radius_m=self.radius,
        )
        for fix in fixes:
            await self.handle_data(fix_to_cot(
                fix, agency=self.agency, uid_prefix=self.uid_prefix,
                cot_type=self.cot_type, stale_seconds=self.stale,
                route_names=self.route_names,
            ))
        return len(fixes)

    async def run(self, _number_of_iterations: int = -1) -> None:
        last_count = None
        while True:
            try:
                count = await self.poll_once()
                if count != last_count:
                    log.info("%s: %d vehicles in service", self.agency, count)
                    last_count = count
            except Exception as exc:  # feed down, bad data: keep trying
                log.warning("Couldn't read %s: %s: %s", self.feed_url, type(exc).__name__, exc)
            await asyncio.sleep(self.interval)


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="tak-transit",
        description="Send live transit vehicle positions (GTFS-Realtime) to a TAK Server.",
        epilog="Built-in agencies: " + "; ".join(
            f"{k} = {a.description}" for k, a in AGENCIES.items()
        ) + ". Settings can also come from a config file ([tak_transit] section).",
    )
    p.add_argument("--version", action="version", version=f"%(prog)s {__version__}")
    p.add_argument("-c", "--config", help="INI config file with a [tak_transit] section")
    add_connection_args(p)

    g = p.add_argument_group("transit feed")
    g.add_argument("-a", "--agency", choices=sorted(AGENCIES),
                   help="use a built-in agency's feeds")
    g.add_argument("--feed", help="GTFS-Realtime vehicle positions URL (any agency)")
    g.add_argument("--static", help="GTFS schedule .zip URL, for route names (optional)")
    g.add_argument("--name", help="short agency name for callsigns, e.g. LINK")
    g.add_argument("-i", "--interval", type=float,
                   help=f"seconds between polls (default {TRANSIT_DEFAULTS['interval']})")
    g.add_argument("--stale", type=float,
                   help=f"seconds until an icon goes stale (default {TRANSIT_DEFAULTS['stale']})")
    g.add_argument("--max-age", type=float,
                   help="skip vehicles whose last report is older than this many seconds "
                        f"(default {TRANSIT_DEFAULTS['max_age']}; 0 = keep all)")
    g.add_argument("--cot-type", help=f"CoT type (default {TRANSIT_DEFAULTS['cot_type']})")
    g.add_argument("--uid-prefix", help="UID prefix (default TRANSIT-<NAME>)")
    g.add_argument("--gpsd", nargs="?", const="localhost", metavar="HOST[:PORT]",
                   help="with --radius, only send vehicles near the gpsd position")
    g.add_argument("--lat", type=float, help="with --radius, center latitude")
    g.add_argument("--lon", type=float, help="with --radius, center longitude")
    g.add_argument("--radius", type=float,
                   help="only send vehicles within this many meters of the center")
    g.add_argument("--duration", type=float, help="stop after this many seconds")
    g.add_argument("-v", "--verbose", action="store_true", help="debug logging")
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
        stream=sys.stderr,
    )
    cfg = load_config(
        args, section=SECTION, defaults=TRANSIT_DEFAULTS,
        extra_keys=("agency", "feed", "static", "name", "max_age", "cot_type"),
    )

    preset = AGENCIES.get(cfg.get("agency", ""))
    feed_url = cfg.get("feed") or (preset.feed if preset else "")
    static_url = cfg.get("static") or (preset.static if preset else "")
    agency = cfg.get("name") or (preset.name if preset else "TRANSIT")
    if not feed_url:
        print("tak-transit: error: give --agency or --feed", file=sys.stderr)
        return 2

    center = None
    if float(cfg["radius"]) > 0:
        if cfg.get("gpsd"):
            try:
                lat, lon, _ = read_fix(*parse_hostport(cfg["gpsd"]))
            except (OSError, ValueError) as exc:
                log.error("Couldn't get a position from gpsd: %s", exc)
                return 1
            center = (lat, lon)
        elif cfg.get("lat") and cfg.get("lon"):
            center = (float(cfg["lat"]), float(cfg["lon"]))
        else:
            print("tak-transit: error: --radius needs --gpsd or --lat/--lon", file=sys.stderr)
            return 2

    route_names: dict[str, str] = {}
    if static_url:
        try:
            route_names = fetch_route_names(static_url)
            log.info("Loaded %d route names", len(route_names))
        except Exception as exc:
            log.warning("No route names (%s: %s); using route IDs", type(exc).__name__, exc)

    apply_pref_package(cfg)
    try:
        enroll(cfg)
    except SystemExit:
        raise
    except Exception as exc:
        log.error("Certificate enrollment failed: %s: %s", type(exc).__name__, exc)
        return 1

    log.info("Relaying %s vehicles from %s -> %s every %ss",
             agency, feed_url, cfg["COT_URL"], cfg["interval"])
    worker = lambda queue: TransitWorker(  # noqa: E731
        queue, cfg, agency=agency, feed_url=feed_url,
        route_names=route_names, center=center,
    )
    try:
        asyncio.run(run_worker(cfg, worker, args.duration))
    except KeyboardInterrupt:
        log.info("Stopped")
    return 0


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main())

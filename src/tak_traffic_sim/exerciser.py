"""tak-exerciser: one service that fills a TAK Server with real and simulated
activity around a location.

Location: a fixed point, gpsd, or a TAK user to follow.
Sources (any combination):
  * ADS-B aircraft from your own decoder (RTL-SDR) and/or adsb.lol
  * TomTom live road incidents (crashes, jams, closures, roadworks)
  * simulated traffic, optionally on real OpenStreetMap streets
  * live transit vehicles from a GTFS-Realtime feed
"""

from __future__ import annotations

import argparse
import asyncio
import contextlib
import logging
import os
import sys
import time
import urllib.error
from configparser import ConfigParser, SectionProxy

from . import __version__, adsb, tomtom
from .cli import (add_connection_args, apply_pref_package, enroll, load_config, log,
                  make_fleet, pytak, run_workers)
from .location import Location, follow_task, gpsd_task
from .sim import parse_mix
from .transit import AGENCIES, TransitWorker, fetch_route_names, http_get

SECTION = "tak_exerciser"
DEFAULTS = {
    "radius": "20000",
    "adsb_interval": "5",
    "adsb_lol_interval": "15",
    "adsb_stale": "60",
    "tomtom_interval": "300",
    "tomtom_stale": "1200",
    "tomtom_language": "en-US",
    "sim_radius": "3000",
    "sim_interval": "2",
    "stale": "60",
    "uid_prefix": "TRAFFIC-SIM",
    "transit_interval": "15",
    "transit_stale": "120",
    "max_age": "600",
    "cot_type": "a-n-G-E-V-C",
    "recenter": "1000",
}
EXTRA_KEYS = (
    "follow", "adsb_local", "adsb_lol", "adsb_interval", "adsb_lol_interval",
    "tomtom_key", "tomtom_interval", "sim_radius", "sim_interval",
    "transit", "transit_feed", "transit_static", "transit_name", "transit_interval",
    "recenter",
)


def _truthy(value: str | None) -> bool:
    return str(value or "").strip().lower() in ("1", "yes", "true", "on")


class LocationWorker(pytak.QueueWorker):
    """Base for workers that wait for a known center before doing anything."""

    def __init__(self, queue, config: SectionProxy, location: Location) -> None:
        super().__init__(queue, config)
        self.location = location

    async def handle_data(self, data: bytes) -> None:
        await self.put_queue(data)

    async def sleep_or_recenter(self, seconds: float) -> None:
        """Sleep, but wake early if the center moves."""
        version = self.location.version
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline and self.location.version == version:
            await asyncio.sleep(min(1.0, deadline - time.monotonic()))


class AdsbWorker(LocationWorker):
    def __init__(self, queue, config, location, *, local_url: str, use_lol: bool) -> None:
        super().__init__(queue, config, location)
        self.local_url = local_url
        self.use_lol = use_lol
        self.radius = float(config["radius"])
        self.interval = float(config["adsb_interval"])
        self.lol_interval = max(10.0, float(config["adsb_lol_interval"]))
        self.stale = float(config["adsb_stale"])
        self._last_lol = 0.0
        self._lol_cache: list[dict] = []  # reused between (slower) adsb.lol polls
        self._last_count = None

    async def poll_once(self) -> int:
        center = (self.location.lat, self.location.lon)
        found: dict[str, tuple[dict, str]] = {}
        if self.use_lol and time.monotonic() - self._last_lol >= self.lol_interval:
            self._last_lol = time.monotonic()
            try:
                raw = await asyncio.to_thread(http_get, adsb.adsb_lol_url(*center, self.radius))
                self._lol_cache = adsb.parse_aircraft(raw)
            except Exception as exc:
                log.warning("adsb.lol: %s: %s", type(exc).__name__, exc)
        for ac in self._lol_cache:
            found[ac.get("hex", "")] = (ac, "adsb.lol")
        if self.local_url:
            try:
                raw = await asyncio.to_thread(http_get, self.local_url, 10.0)
                for ac in adsb.parse_aircraft(raw):  # local receiver wins
                    found[ac.get("hex", "")] = (ac, "local receiver")
            except Exception as exc:
                log.warning("ADS-B receiver %s: %s: %s", self.local_url, type(exc).__name__, exc)
        keep = adsb.select_aircraft([a for a, _ in found.values()], center=center,
                                    radius_m=self.radius)
        sources = {id(a): s for a, s in found.values()}
        for ac in keep:
            cot = adsb.aircraft_to_cot(ac, stale_seconds=self.stale, source=sources[id(ac)])
            if cot:
                await self.handle_data(cot)
        return len(keep)

    async def run(self, _=-1) -> None:
        await self.location.ready.wait()
        while True:
            count = await self.poll_once()
            if count != self._last_count:
                log.info("ADS-B: %d aircraft within %.0f km", count, self.radius / 1000)
                self._last_count = count
            await asyncio.sleep(self.interval)


class TomTomWorker(LocationWorker):
    def __init__(self, queue, config, location, *, key: str, state: dict) -> None:
        super().__init__(queue, config, location)
        self.key = key
        self.radius = min(float(config["radius"]), tomtom.MAX_RADIUS_M)
        self.interval = float(config["tomtom_interval"])
        self.stale = float(config["tomtom_stale"])
        self.language = config["tomtom_language"]
        # uid -> CoT type of everything on the map; kept across reconnects.
        self.state = state.setdefault("tomtom", {})

    async def poll_once(self) -> int:
        url = tomtom.incidents_url(self.key, self.location.lat, self.location.lon,
                                   self.radius, self.language)
        raw = await asyncio.to_thread(http_get, url)
        incidents = tomtom.parse_incidents(raw)
        current: dict[str, str] = {}
        for inc in incidents:
            for uid, cot in tomtom.incident_to_cot(inc, stale_seconds=self.stale).items():
                current[uid] = tomtom.LINE_TYPE if uid.endswith("-line") else tomtom.MARKER_TYPE
                await self.handle_data(cot)
        for uid in set(self.state) - set(current):
            await self.handle_data(tomtom.delete_cot(uid, self.state[uid]))
        self.state.clear()
        self.state.update(current)
        return len(incidents)

    async def run(self, _=-1) -> None:
        await self.location.ready.wait()
        while True:
            try:
                count = await self.poll_once()
                log.info("TomTom: %d incidents within %.0f km", count, self.radius / 1000)
            except urllib.error.HTTPError as exc:
                hint = " (check the API key)" if exc.code in (401, 403) else ""
                log.warning("TomTom: HTTP %d%s", exc.code, hint)
            except Exception as exc:
                log.warning("TomTom: %s: %s", type(exc).__name__, tomtom.redact(str(exc)))
            await self.sleep_or_recenter(self.interval)


class SimWorker(LocationWorker):
    """Simulated traffic that is rebuilt around the center when it moves."""

    def __init__(self, queue, config, location, *, mix, seed, state: dict) -> None:
        super().__init__(queue, config, location)
        self.mix = mix
        self.seed = seed
        self.radius = float(config["sim_radius"])
        self.interval = float(config["sim_interval"])
        self.stale = float(config["stale"])
        self.state = state.setdefault("sim", {"version": None, "fleet": []})

    async def run(self, _=-1) -> None:
        await self.location.ready.wait()
        last = None
        while True:
            if self.state["version"] != self.location.version:
                version = self.location.version
                lat, lon = self.location.lat, self.location.lon
                self.state["fleet"] = await asyncio.to_thread(
                    make_fleet, self.config, self.mix, lat, lon, self.radius, self.seed)
                self.state["version"] = version
                last = None
                log.info("Simulating %d units within %.0f m of %.5f, %.5f",
                         len(self.state["fleet"]), self.radius, lat, lon)
            now = time.monotonic()
            dt = 0.0 if last is None else now - last
            last = now
            for vehicle in self.state["fleet"]:
                if dt:
                    vehicle.move(dt)
                await self.handle_data(vehicle.to_cot(stale_seconds=self.stale))
            await asyncio.sleep(self.interval)


class LocalTransitWorker(TransitWorker):
    """Transit worker that filters around the shared (possibly moving) center."""

    def __init__(self, queue, config, location, **kwargs) -> None:
        super().__init__(queue, config, center=None, **kwargs)
        self.location = location

    async def poll_once(self) -> int:
        if self.radius > 0 and self.location.known:
            self.center = (self.location.lat, self.location.lon)
        return await super().poll_once()


class FollowWorker(pytak.QueueWorker):
    """Reads what the server sends us and centers on one user's reports."""

    def __init__(self, queue, config, location: Location, who: str) -> None:
        super().__init__(queue, config)
        self.location = location
        self.who = who

    async def handle_data(self, data: bytes) -> None:  # pragma: no cover - unused
        pass

    async def run(self, _=-1) -> None:
        await follow_task(self.location, self.queue, self.who)


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="tak-exerciser",
        description="Fill a TAK Server with live and simulated activity around a location: "
                    "ADS-B aircraft, TomTom road incidents, simulated traffic and transit.",
        epilog="Every option can also go in a config file, in a [tak_exerciser] section, "
               "using the option name with underscores (e.g. adsb_local = ...).",
    )
    p.add_argument("--version", action="version", version=f"%(prog)s {__version__}")
    p.add_argument("-c", "--config", help="INI config file with a [tak_exerciser] section")
    add_connection_args(p)

    g = p.add_argument_group("location (pick one)")
    g.add_argument("--lat", type=float, help="fixed center latitude")
    g.add_argument("--lon", type=float, help="fixed center longitude")
    g.add_argument("--gpsd", nargs="?", const="localhost", metavar="HOST[:PORT]",
                   help="follow the gpsd position (default localhost:2947)")
    g.add_argument("--follow", metavar="CALLSIGN",
                   help="follow a TAK user's position (callsign or UID) as the server reports it")
    g.add_argument("--radius", type=float,
                   help=f"area for ADS-B, incidents and transit, meters (default {DEFAULTS['radius']})")
    g.add_argument("--recenter", type=float,
                   help=f"move the area once the center moves this far, meters "
                        f"(default {DEFAULTS['recenter']})")

    g = p.add_argument_group("ADS-B aircraft")
    g.add_argument("--adsb-local", metavar="URL",
                   help="your decoder's aircraft.json, e.g. http://localhost:8080/data/aircraft.json")
    g.add_argument("--adsb-lol", action="store_true",
                   help="also get aircraft from adsb.lol (free, no key)")
    g.add_argument("--adsb-interval", type=float, help="seconds between polls (default 5)")

    g = p.add_argument_group("TomTom road incidents")
    g.add_argument("--tomtom", action="store_true",
                   help="show live incidents; key from --tomtom-key or TOMTOM_API_KEY")
    g.add_argument("--tomtom-key", help="TomTom API key")
    g.add_argument("--tomtom-interval", type=float,
                   help=f"seconds between polls (default {DEFAULTS['tomtom_interval']}; "
                        "mind your free-tier quota)")

    g = p.add_argument_group("simulated traffic")
    g.add_argument("-n", "--sim", dest="count", type=int, metavar="N",
                   help="simulate N cars (shortcut for --mix car:N)")
    g.add_argument("-m", "--mix", help="simulated units, e.g. car:15,truck:3,ems:2,helo:1")
    g.add_argument("--roads", action="store_true", help="drive on real OpenStreetMap streets")
    g.add_argument("--roads-file", metavar="FILE", help="saved Overpass JSON street network")
    g.add_argument("--sim-radius", type=float,
                   help=f"simulation area, meters (default {DEFAULTS['sim_radius']})")
    g.add_argument("--seed", type=int, help="random seed for the simulation")

    g = p.add_argument_group("transit")
    g.add_argument("--transit", choices=sorted(AGENCIES), help="built-in agency feed")
    g.add_argument("--transit-feed", metavar="URL", help="any GTFS-Realtime vehicle positions URL")
    g.add_argument("--transit-static", metavar="URL", help="GTFS schedule .zip, for route names")
    g.add_argument("--transit-name", help="agency name for callsigns")

    p.add_argument("--duration", type=float, help="stop after this many seconds")
    p.add_argument("-v", "--verbose", action="store_true", help="debug logging")
    return p


def build_config(args, environ=os.environ) -> SectionProxy:
    cfg = load_config(args, environ=environ, section=SECTION, defaults=DEFAULTS,
                      extra_keys=EXTRA_KEYS)
    if not cfg.get("tomtom_key") and environ.get("TOMTOM_API_KEY"):
        cfg["tomtom_key"] = environ["TOMTOM_API_KEY"]
    if args.tomtom:
        cfg["tomtom"] = "yes"
    if args.adsb_lol:
        cfg["adsb_lol"] = "yes"
    return cfg


def plan(cfg: SectionProxy) -> dict:
    """Work out which sources are on, and check the settings make sense."""
    errors = []
    sources = {}
    if cfg.get("adsb_local") or _truthy(cfg.get("adsb_lol")):
        sources["adsb"] = True
    if _truthy(cfg.get("tomtom")):
        if not cfg.get("tomtom_key"):
            errors.append("--tomtom needs a key: --tomtom-key or TOMTOM_API_KEY")
        sources["tomtom"] = True
    if cfg.get("mix"):
        sources["sim"] = True
    if cfg.get("transit") or cfg.get("transit_feed"):
        sources["transit"] = True
    if not sources:
        errors.append("nothing to do: turn on at least one of --adsb-local, --adsb-lol, "
                      "--tomtom, --sim/--mix, --transit/--transit-feed")

    modes = [m for m in ("gpsd", "follow") if cfg.get(m)]
    fixed = cfg.get("lat") and cfg.get("lon")
    if fixed:
        modes.append("fixed")
    if not modes:
        errors.append("no location: give --lat/--lon, --gpsd or --follow")
    elif len(modes) > 1:
        errors.append(f"choose one location source, not {' and '.join(modes)}")
    return {"sources": sources, "location": modes[0] if modes else None, "errors": errors}


def derived(cfg: SectionProxy, **overrides) -> SectionProxy:
    """A copy of ``cfg`` with some keys replaced."""
    parser = ConfigParser(interpolation=None)
    parser.optionxform = str
    parser[SECTION] = dict(cfg.items())
    for k, v in overrides.items():
        parser[SECTION][k] = str(v)
    return parser[SECTION]


async def serve(cfg: SectionProxy, plan_: dict, duration: float | None, seed=None) -> None:
    fixed = plan_["location"] == "fixed"
    location = Location(
        float(cfg["lat"]) if fixed else None,
        float(cfg["lon"]) if fixed else None,
        recenter_m=float(cfg["recenter"]),
    )
    state: dict = {}
    sources = plan_["sources"]

    transit_kwargs = None
    if sources.get("transit"):
        preset = AGENCIES.get(cfg.get("transit", ""))
        feed = cfg.get("transit_feed") or preset.feed
        static = cfg.get("transit_static") or (preset.static if preset else "")
        names = {}
        if static:
            try:
                names = await asyncio.to_thread(fetch_route_names, static)
            except Exception as exc:
                log.warning("Transit route names unavailable (%s)", exc)
        agency = cfg.get("transit_name") or (preset.name if preset else "TRANSIT")
        transit_kwargs = dict(agency=agency, feed_url=feed, route_names=names)
        # TransitWorker reads interval/stale/uid_prefix, which mean something
        # else for the simulator, so give it its own copy of the settings.
        transit_cfg = derived(cfg, interval=cfg["transit_interval"],
                              stale=cfg["transit_stale"], uid_prefix=f"TRANSIT-{agency.upper()}")

    def make_workers(clitool):
        workers = []
        if plan_["location"] == "follow":
            workers.append(FollowWorker(clitool.rx_queue, cfg, location, cfg["follow"]))
        if sources.get("adsb"):
            workers.append(AdsbWorker(clitool.tx_queue, cfg, location,
                                      local_url=cfg.get("adsb_local", ""),
                                      use_lol=_truthy(cfg.get("adsb_lol"))))
        if sources.get("tomtom"):
            workers.append(TomTomWorker(clitool.tx_queue, cfg, location,
                                        key=cfg["tomtom_key"], state=state))
        if sources.get("sim"):
            workers.append(SimWorker(clitool.tx_queue, cfg, location,
                                     mix=parse_mix(cfg["mix"]), seed=seed, state=state))
        if transit_kwargs:
            workers.append(LocalTransitWorker(clitool.tx_queue, transit_cfg, location,
                                              **transit_kwargs))
        return workers

    side_tasks = []
    if plan_["location"] == "gpsd":
        side_tasks.append(asyncio.ensure_future(gpsd_task(location, cfg["gpsd"])))
    try:
        await run_workers(cfg, make_workers, duration)
    finally:
        for t in side_tasks:
            t.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await t


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
        stream=sys.stderr,
    )
    cfg = build_config(args)
    p = plan(cfg)
    if p["errors"]:
        for e in p["errors"]:
            print(f"tak-exerciser: error: {e}", file=sys.stderr)
        return 2
    if p["sources"].get("sim"):
        try:
            parse_mix(cfg["mix"])
        except ValueError as exc:
            print(f"tak-exerciser: error: {exc}", file=sys.stderr)
            return 2

    if p["location"] == "follow":
        # Following needs to read from the server, so drop "write-only".
        cfg["COT_URL"] = cfg["COT_URL"].replace("+wo", "")

    apply_pref_package(cfg)
    try:
        enroll(cfg)
    except SystemExit:
        raise
    except Exception as exc:
        log.error("Certificate enrollment failed: %s: %s", type(exc).__name__, exc)
        return 1

    log.info("Sources: %s; location: %s; sending to %s",
             ", ".join(p["sources"]), p["location"], cfg["COT_URL"])
    try:
        asyncio.run(serve(cfg, p, args.duration, seed=args.seed))
    except KeyboardInterrupt:
        log.info("Stopped")
    return 0


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main())

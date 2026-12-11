"""Command-line entry point: push simulated traffic to a TAK Server with PyTAK."""

from __future__ import annotations

import argparse
import asyncio
import contextlib
import getpass
import json
import logging
import os
import sys
import warnings
from configparser import ConfigParser, SectionProxy
from urllib.parse import urlencode, urlparse

with warnings.catch_warnings():
    # PyTAK warns at import time about optional extras we may not need.
    warnings.simplefilter("ignore", UserWarning)
    import pytak

from . import __version__
from .gps import parse_hostport, read_fix
from .roads import RoadNetwork, build_road_fleet, fetch_osm
from .sim import PROFILES, Vehicle, build_fleet, parse_mix

SECTION = "tak_traffic_sim"
log = logging.getLogger("tak_traffic_sim")

# Defaults for simulation settings. Each can be set in the config file
# (lower-case key in the [tak_traffic_sim] section) or on the command line.
SIM_DEFAULTS = {
    "lat": "27.8428",
    "lon": "-82.6995",
    "radius": "3000",
    "mix": "car:10",
    "interval": "2.0",
    "stale": "60",
    "uid_prefix": "TRAFFIC-SIM",
}

# PyTAK settings we read from the environment as well as the config file.
PYTAK_ENV_KEYS = (
    "COT_URL",
    "PREF_PACKAGE",
    "PYTAK_TLS_CLIENT_CERT",
    "PYTAK_TLS_CLIENT_KEY",
    "PYTAK_TLS_CLIENT_CAFILE",
    "PYTAK_TLS_CLIENT_PASSWORD",
    "PYTAK_TLS_DONT_VERIFY",
    "PYTAK_TLS_DONT_CHECK_HOSTNAME",
    "PYTAK_NO_HELLO",
    "DEBUG",
)


class TrafficWorker(pytak.QueueWorker):
    """Moves the fleet and queues one CoT event per vehicle every interval."""

    def __init__(self, queue, config: SectionProxy, fleet: list[Vehicle],
                 interval: float, stale: float) -> None:
        super().__init__(queue, config)
        self.fleet = fleet
        self.interval = interval
        self.stale = stale

    async def handle_data(self, data: bytes) -> None:
        await self.put_queue(data)

    async def run(self, _number_of_iterations: int = -1) -> None:
        loop = asyncio.get_running_loop()
        last = None
        updates = 0
        while True:
            now = loop.time()
            # Move by real elapsed time, so speeds stay right under load.
            dt = 0.0 if last is None else now - last
            last = now
            for vehicle in self.fleet:
                if dt:
                    vehicle.move(dt)
                await self.handle_data(vehicle.to_cot(stale_seconds=self.stale))
            updates += 1
            if updates == 1 or updates % 30 == 0:
                log.info("Update %d: queued %d events", updates, len(self.fleet))
            await asyncio.sleep(self.interval)


def add_connection_args(p: argparse.ArgumentParser) -> None:
    """TAK Server connection options shared by all the commands."""
    conn = p.add_argument_group("connection")
    conn.add_argument(
        "-u", "--url",
        help="TAK Server CoT URL, e.g. tcp://host:8087 or tls://host:8089 "
             "(default: tcp://127.0.0.1:8087). Use log://stdout to print instead.",
    )
    conn.add_argument("-p", "--package", help="TAK data package .zip (sets URL and certs)")
    conn.add_argument("--cert", help="client certificate (PEM, or .p12 with --cert-password)")
    conn.add_argument("--key", help="client private key (PEM)")
    conn.add_argument("--cafile", help="CA certificate(s) for verifying the server (PEM)")
    conn.add_argument("--cert-password", help="password for the client cert/key")
    conn.add_argument(
        "--username",
        help="TAK Server user to enroll for a client certificate (port 8446). "
             "Also read from TAK_USERNAME.",
    )
    conn.add_argument(
        "--password",
        help="password for --username. Also read from TAK_PASSWORD; "
             "prompted for if neither is set.",
    )
    conn.add_argument(
        "--insecure", action="store_true",
        help="don't verify the server certificate or hostname (self-signed lab servers)",
    )
    conn.add_argument(
        "--dry-run", action="store_true",
        help="print CoT XML to stdout instead of connecting (same as --url log://stdout)",
    )


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="tak-traffic-sim",
        description=(
            "Push simulated, moving traffic to a TAK Server as Cursor on Target "
            "events, so connected clients (ATAK, WinTAK, iTAK, TAK-X...) "
            "have something to display."
        ),
        epilog=(
            "Vehicle types: " + ", ".join(
                f"{p.name} ({p.cot_type})" for p in PROFILES.values()
            )
            + ". Settings can also come from a config file ([tak_traffic_sim] "
            "section) or from environment variables such as COT_URL and "
            "PYTAK_TLS_CLIENT_CERT. Command-line flags win."
        ),
    )
    p.add_argument("--version", action="version", version=f"%(prog)s {__version__}")
    p.add_argument("-c", "--config", help="INI config file with a [tak_traffic_sim] section")

    add_connection_args(p)

    sim = p.add_argument_group("simulation")
    sim.add_argument(
        "--gpsd", nargs="?", const="localhost", metavar="HOST[:PORT]",
        help="center on the position from gpsd (default localhost:2947); "
             "overrides --lat/--lon",
    )
    sim.add_argument(
        "--roads", action="store_true",
        help="drive ground units along real streets, downloaded from "
             "OpenStreetMap and cached",
    )
    sim.add_argument(
        "--roads-file", metavar="FILE",
        help="use this Overpass JSON file for the street network instead of downloading",
    )
    sim.add_argument("--lat", type=float, help=f"center latitude (default {SIM_DEFAULTS['lat']})")
    sim.add_argument("--lon", type=float, help=f"center longitude (default {SIM_DEFAULTS['lon']})")
    sim.add_argument("--radius", type=float,
                     help=f"operating radius in meters (default {SIM_DEFAULTS['radius']})")
    sim.add_argument("-n", "--count", type=int,
                     help="number of cars (shortcut for --mix car:N)")
    sim.add_argument("-m", "--mix",
                     help=f"vehicle mix, e.g. car:8,truck:2,ems:1,helo:1 "
                          f"(default {SIM_DEFAULTS['mix']})")
    sim.add_argument("-i", "--interval", type=float,
                     help=f"seconds between updates (default {SIM_DEFAULTS['interval']})")
    sim.add_argument("--stale", type=float,
                     help=f"seconds until an icon goes stale if updates stop "
                          f"(default {SIM_DEFAULTS['stale']})")
    sim.add_argument("--uid-prefix",
                     help=f"prefix for event UIDs; use different prefixes to run several "
                          f"simulators at once (default {SIM_DEFAULTS['uid_prefix']})")
    sim.add_argument("--seed", type=int, help="random seed for repeatable runs")
    sim.add_argument("--duration", type=float, help="stop after this many seconds")
    sim.add_argument("-v", "--verbose", action="store_true", help="debug logging")
    return p


def load_config(args: argparse.Namespace, environ=os.environ, section: str = SECTION,
                defaults: dict | None = None, extra_keys: tuple = ()) -> SectionProxy:
    """Merge settings: defaults < config file < environment < command line.

    ``extra_keys`` names further command-line options to copy into the config
    under their own names (for commands other than the simulator).
    """
    parser = ConfigParser(interpolation=None)
    parser.optionxform = str  # keep PyTAK's upper-case keys as-is
    parser[section] = {}
    cfg = parser[section]

    cfg["COT_URL"] = "tcp://127.0.0.1:8087"
    for k, v in (SIM_DEFAULTS if defaults is None else defaults).items():
        cfg[k] = v

    config_file = getattr(args, "config", None)
    if config_file:
        if not os.path.exists(config_file):
            raise SystemExit(f"config file not found: {config_file}")
        file_cfg = ConfigParser(interpolation=None)
        file_cfg.optionxform = str
        file_cfg.read(config_file)
        if file_cfg.has_section(section):
            for k, v in file_cfg[section].items():
                cfg[k] = v

    for key in PYTAK_ENV_KEYS:
        if environ.get(key):
            cfg[key] = environ[key]

    cli_map = {
        "url": "COT_URL",
        "package": "PREF_PACKAGE",
        "cert": "PYTAK_TLS_CLIENT_CERT",
        "key": "PYTAK_TLS_CLIENT_KEY",
        "cafile": "PYTAK_TLS_CLIENT_CAFILE",
        "cert_password": "PYTAK_TLS_CLIENT_PASSWORD",
        "lat": "lat",
        "lon": "lon",
        "radius": "radius",
        "mix": "mix",
        "interval": "interval",
        "stale": "stale",
        "uid_prefix": "uid_prefix",
        "gpsd": "gpsd",
        "roads_file": "roads_file",
    }
    cli_map.update({k: k for k in extra_keys})
    for attr, key in cli_map.items():
        val = getattr(args, attr, None)
        if val is not None:
            cfg[key] = str(val)
    if getattr(args, "roads", False) or getattr(args, "roads_file", None):
        cfg["roads"] = "yes"
    if getattr(args, "count", None) is not None:
        cfg["mix"] = f"car:{args.count}"
    if args.insecure:
        cfg["insecure"] = "1"
        cfg["PYTAK_TLS_DONT_VERIFY"] = "1"
        cfg["PYTAK_TLS_DONT_CHECK_HOSTNAME"] = "1"
    if args.dry_run:
        cfg["COT_URL"] = "log://stdout"
        cfg.pop("PREF_PACKAGE", None)
    if args.verbose:
        cfg["DEBUG"] = "1"

    for attr, key, env in (("username", "tak_username", "TAK_USERNAME"),
                           ("password", "tak_password", "TAK_PASSWORD")):
        val = getattr(args, attr, None) or environ.get(env)
        if val:
            cfg[key] = val
    if args.dry_run:
        cfg.pop("tak_username", None)
    return cfg


def enrollment_url(cot_url: str, username: str, password: str) -> str:
    """Build PyTAK's tak:// enrollment URL from a tls:// CoT URL.

    The CoT port (8089 unless given) is passed explicitly so PyTAK connects
    with plain streaming TLS after enrolling, instead of WebSockets on 8443.
    """
    parsed = urlparse(cot_url)
    if not parsed.hostname:
        raise ValueError(f"can't find a server host name in URL {cot_url!r}")
    port = parsed.port or 8089
    query = urlencode({"host": f"{parsed.hostname}:{port}",
                       "username": username, "token": password})
    return f"tak://com.atakmap.app/enroll?{query}"


def enroll(cfg: SectionProxy) -> None:
    """Get (or reuse a cached) client certificate using a TAK user and password.

    PyTAK enrolls against the server's certificate-signing API on port 8446,
    caches the .p12 under ~/.pytak/certs/, and reuses it on later runs while
    it is still valid.
    """
    username = cfg.get("tak_username")
    if not username:
        return
    password = cfg.get("tak_password")
    if not password:
        if not sys.stdin.isatty():
            raise SystemExit("--username given but no password: use --password or TAK_PASSWORD")
        password = getpass.getpass(f"TAK Server password for {username}: ")

    cot_url = cfg["COT_URL"]
    scheme = urlparse(cot_url).scheme
    if scheme.split("+")[0] not in ("tls", "ssl"):
        log.warning("--username implies TLS; connecting with tls:// instead of %s://", scheme)
        scheme = "tls"
    host = urlparse(cot_url).hostname
    log.info("Enrolling for a client certificate as %s on %s:8446", username, host)
    result = asyncio.run(pytak.resolve_tak_url(enrollment_url(cot_url, username, password)))

    # Keep modifiers such as "+wo" from the URL the user gave.
    result["COT_URL"] = result["COT_URL"].replace("tls://", f"{scheme}://", 1)
    if cfg.get("PYTAK_TLS_CLIENT_CAFILE") and not cfg.get("insecure"):
        # A CA bundle was given, so verify the server against it.
        result.pop("PYTAK_TLS_DONT_VERIFY", None)
        result.pop("PYTAK_TLS_DONT_CHECK_HOSTNAME", None)
    for k, v in result.items():
        cfg[k] = v
    log.info("Using client certificate %s", cfg["PYTAK_TLS_CLIENT_CERT"])


def apply_pref_package(cfg: SectionProxy) -> None:
    """Fill COT_URL and TLS cert paths from a TAK data package, if one is given."""
    package = cfg.get("PREF_PACKAGE")
    if not package:
        return
    if not os.path.exists(package):
        raise SystemExit(f"data package not found: {package}")
    log.info("Reading connection settings from data package %s", package)
    for k, v in pytak.read_pref_package(package).items():
        if v:
            cfg[k] = v


async def run(cfg: SectionProxy, fleet: list[Vehicle], duration: float | None) -> None:
    interval = float(cfg["interval"])
    stale = float(cfg["stale"])
    # The fleet lives outside the worker, so it keeps moving across
    # reconnects and icons don't jump.
    await run_worker(
        cfg, lambda queue: TrafficWorker(queue, cfg, fleet, interval, stale), duration
    )


async def run_worker(cfg: SectionProxy, make_worker, duration: float | None = None) -> None:
    """Run ``make_worker(tx_queue)`` against the TAK Server, reconnecting on
    network errors, optionally for a limited ``duration`` in seconds."""
    await run_workers(cfg, lambda clitool: [make_worker(clitool.tx_queue)], duration)


async def run_workers(cfg: SectionProxy, make_workers, duration: float | None = None) -> None:
    """Like ``run_worker``, but ``make_workers(clitool)`` returns a list of
    workers, which can use both ``clitool.tx_queue`` and ``clitool.rx_queue``."""

    async def run_once() -> None:
        # Fresh CLITool and queues for each connection attempt.
        clitool = pytak.CLITool(cfg)
        await clitool.setup()
        clitool.add_tasks(set(make_workers(clitool)))
        await clitool.run()

    supervise = getattr(pytak, "supervise_with_reconnect", None)
    main = supervise(cfg, run_once) if supervise else run_once()

    if duration is None:
        await main
        return
    task = asyncio.ensure_future(main)
    try:
        await asyncio.wait_for(asyncio.shield(task), timeout=duration)
    except asyncio.TimeoutError:
        log.info("Duration of %.0fs reached, stopping", duration)
        task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await task


def make_fleet(cfg: SectionProxy, mix, lat: float, lon: float, radius: float,
               seed: int | None) -> list[Vehicle]:
    """Build the fleet, on real roads if asked and possible."""
    if cfg.getboolean("roads", fallback=False):
        try:
            if cfg.get("roads_file"):
                with open(cfg["roads_file"]) as f:
                    data = json.load(f)
            else:
                data = fetch_osm(lat, lon, radius)
            network = RoadNetwork.from_overpass(data)
            fleet = build_road_fleet(mix, lat, lon, radius, network, cfg["uid_prefix"], seed)
            log.info("Road network: %d intersections/points, %d road segments",
                     len(network.nodes), network.edge_count)
            return fleet
        except Exception as exc:  # network down, Overpass busy, no roads here...
            log.warning("Can't use road network (%s: %s); units will move freely",
                        type(exc).__name__, exc)
    return build_fleet(mix, lat, lon, radius, cfg["uid_prefix"], seed)


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
        stream=sys.stderr,
    )
    cfg = load_config(args)

    try:
        mix = parse_mix(cfg["mix"])
        lat, lon = float(cfg["lat"]), float(cfg["lon"])
        radius, interval = float(cfg["radius"]), float(cfg["interval"])
    except ValueError as exc:
        print(f"tak-traffic-sim: error: {exc}", file=sys.stderr)
        return 2
    if not (-90 <= lat <= 90 and -180 <= lon <= 180):
        print("tak-traffic-sim: error: lat/lon out of range", file=sys.stderr)
        return 2
    if radius <= 0 or interval <= 0:
        print("tak-traffic-sim: error: radius and interval must be > 0", file=sys.stderr)
        return 2

    apply_pref_package(cfg)
    try:
        enroll(cfg)
    except SystemExit:
        raise
    except Exception as exc:
        log.error("Certificate enrollment failed: %s: %s", type(exc).__name__, exc)
        return 1

    if cfg.get("gpsd"):
        try:
            host, port = parse_hostport(cfg["gpsd"])
            log.info("Waiting for a GPS fix from gpsd at %s:%d...", host, port)
            lat, lon, _alt = read_fix(host, port)
        except (OSError, ValueError) as exc:
            log.error("Couldn't get a position from gpsd: %s", exc)
            return 1
        log.info("GPS fix: %.6f, %.6f", lat, lon)

    fleet = make_fleet(cfg, mix, lat, lon, radius, args.seed)
    log.info(
        "Simulating %d units (%s) within %.0f m of %.5f,%.5f -> %s every %.1fs",
        len(fleet), cfg["mix"], radius, lat, lon, cfg["COT_URL"], interval,
    )
    try:
        asyncio.run(run(cfg, fleet, args.duration))
    except KeyboardInterrupt:
        log.info("Stopped")
    return 0


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main())

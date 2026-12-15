"""Command-line interface: tak-feeds {run,feeds,check-config}."""

from __future__ import annotations

import argparse
import logging
import signal
import sys

from . import __version__
from .config import ConfigError, load_config
from .exerciser import Exerciser
from .feeds import REGISTRY
from .gpsd import GpsdClient
from .http import Http
from .transport import StdoutSink, TakConnection, TransportError


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="tak-feeds", description=__doc__)
    p.add_argument("--version", action="version", version=__version__)
    p.add_argument("-v", "--verbose", action="store_true", help="debug logging")
    sub = p.add_subparsers(dest="cmd", required=True)

    run = sub.add_parser("run", help="poll feeds and send CoT to the server")
    run.add_argument("-c", "--config", default="config.toml")
    run.add_argument("--dry-run", action="store_true", help="print CoT to stdout; no server connection")
    run.add_argument("--once", action="store_true", help="poll every feed once, then exit")
    run.add_argument("--duration", type=float, help="stop after this many seconds")
    run.add_argument("--strict", action="store_true", help="fail if any enabled feed lacks its API key (default: skip it)")
    run.add_argument("--keys-file", help="file of NAME=value API keys (overrides [keys] file in the config)")
    _add_location_args(run)
    run.add_argument("--feeds", help="comma-separated feeds to run (overrides config enabled flags)")

    doc = sub.add_parser("doctor", help="check keys, server, gpsd and feeds without sending anything")
    doc.add_argument("-c", "--config", default="config.toml")
    doc.add_argument("--keys-file")
    _add_location_args(doc)
    doc.add_argument("--probe", action="store_true", help="also poll each ready feed once (AIS listens briefly)")
    doc.add_argument("--probe-seconds", type=float, default=15.0, help="how long to listen to streaming feeds")

    sub.add_parser("feeds", help="list available feeds and their defaults")

    chk = sub.add_parser("check-config", help="validate a config file")
    chk.add_argument("-c", "--config", default="config.toml")
    _add_location_args(chk)
    return p


def cmd_feeds() -> int:
    for name, cls in REGISTRY.items():
        key = f"  [needs {cls.key_env}]" if cls.key_env else ""
        cadence = "live " if cls.streaming else f"{cls.default_interval:>5.0f}s"
        print(f"{name:8} {cadence}  {cls.description}{key}")
    return 0


def _add_location_args(p) -> None:
    p.add_argument("--lat", type=float, help="fixed latitude, used when there is no GPS fix (also TAK_LAT)")
    p.add_argument("--lon", type=float, help="fixed longitude (also TAK_LON)")
    p.add_argument("--radius-km", type=float, help="radius around the fixed position (also TAK_RADIUS_KM)")


def _location(args) -> dict:
    return {"lat": args.lat, "lon": args.lon, "radius_km": args.radius_km}


def cmd_doctor(args) -> int:
    from .doctor import run_doctor
    cfg = load_config(args.config, _location(args))
    if args.keys_file:
        cfg.keys.file = args.keys_file
    return run_doctor(cfg, args.probe, args.probe_seconds)


def cmd_run(args) -> int:
    cfg = load_config(args.config, _location(args))
    if args.keys_file:
        cfg.keys.file = args.keys_file
    if args.feeds:
        wanted = [f.strip() for f in args.feeds.split(",") if f.strip()]
        cfg.feeds = {n: {**cfg.feeds.get(n, {}), "enabled": True} for n in wanted}
    sink = StdoutSink() if args.dry_run else TakConnection(cfg.server)
    gps = None
    if cfg.gpsd.enabled:
        gps = GpsdClient(cfg.gpsd.host, cfg.gpsd.port, cfg.gpsd.max_age)
        gps.start()
        if args.once and not gps.wait_for_fix(15):
            fallback = "the fixed location" if cfg.location.lat is not None else "the configured areas only"
            logging.getLogger(__name__).warning("no gpsd fix within 15 s; using %s", fallback)
    ex = Exerciser(cfg, sink, Http(), once=args.once, gps=gps, strict=args.strict)
    logging.getLogger(__name__).info(
        "starting: feeds=%s areas=%s target=%s",
        [f.name for f in ex.feeds], [a.name for a in cfg.areas] + ([cfg.location.name] if cfg.location.lat is not None else []),
        "stdout" if args.dry_run else f"{cfg.server.host}:{cfg.server.port}",
    )
    signal.signal(signal.SIGTERM, lambda *_: ex.stop_event.set())  # `docker stop`: close the connection cleanly
    try:
        ex.run(duration=args.duration)
    finally:
        if gps:
            gps.stop()
    return 0


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)-7s %(message)s",
        stream=sys.stderr,  # keep stdout clean for --dry-run output
    )
    try:
        if args.cmd == "feeds":
            return cmd_feeds()
        if args.cmd == "doctor":
            return cmd_doctor(args)
        if args.cmd == "check-config":
            cfg = load_config(args.config, _location(args))
            where = [f"{len(cfg.areas)} area(s)"]
            if cfg.location.lat is not None:
                where.append(f"fixed location {cfg.location.lat:g}, {cfg.location.lon:g} ({cfg.location.radius_km:g} km)")
            if cfg.gpsd.enabled:
                where.append("gpsd")
            print(f"OK: {', '.join(where)}; feeds: {', '.join(cfg.feeds) or 'all defaults'}")
            return 0
        return cmd_run(args)
    except (ConfigError, TransportError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

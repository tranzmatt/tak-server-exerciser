"""`tak-feeds doctor`: say what is ready before running anything for real."""

from __future__ import annotations

import socket
import ssl
import threading
import time

from .config import Config
from .exerciser import Exerciser  # noqa: F401  (imported for symmetry with the runner)
from .feeds import REGISTRY, StreamContext
from .gpsd import GpsdClient
from .http import Http
from .preflight import make_plan, wanted_key_names
from .transport import TransportError, build_ssl_context


def _check_server(cfg: Config) -> str:
    s = cfg.server
    try:
        raw = socket.create_connection((s.host, s.port), timeout=5)
    except OSError as exc:
        return f"UNREACHABLE: {exc.strerror or exc}"
    try:
        if s.protocol == "tcp":
            return "reachable (plain TCP)"
        ctx = build_ssl_context(s)
        with ctx.wrap_socket(raw, server_hostname=s.host) as tls:
            tls.settimeout(1.5)
            try:
                tls.recv(1)  # TLS 1.3 reports a rejected client cert only on first use
            except TimeoutError:
                pass
            except ssl.SSLError as exc:
                return f"TLS up but the server rejected us: {exc.reason or exc}"
            return f"TLS handshake OK ({tls.version()}, client certificate accepted)"
    except (ssl.SSLError, TransportError, OSError) as exc:
        return f"FAILED: {getattr(exc, 'reason', None) or exc}"
    finally:
        raw.close()


def _probe(feed, areas, seconds: float) -> str:
    try:
        if feed.streaming:
            count, stop = [0], threading.Event()
            threading.Timer(seconds, stop.set).start()
            feed.run(StreamContext(areas=lambda: areas, emit=lambda evs: count.__setitem__(0, count[0] + len(evs)), stop=stop))
            return f"{count[0]} events in {seconds:.0f}s"
        t = time.time()
        return f"{len(feed.fetch(areas))} events in {time.time() - t:.1f}s"
    except Exception as exc:
        return f"ERROR: {exc}"


def run_doctor(cfg: Config, probe: bool = False, probe_seconds: float = 15.0) -> int:
    problems = 0
    names = wanted_key_names(cfg)
    plan = make_plan(cfg)           # also loads keys from the keys file
    sources = plan.key_sources
    print(f"Keys file : {cfg.keys.file or '(none configured)'}")
    for n in sorted(names):
        src = sources[n]
        print(f"  {n:22} {'found in ' + ('keys file' if src == 'file' else 'environment') if src else 'not found'}")

    print("\nServer    :", end=" ")
    status = _check_server(cfg)
    print(f"{cfg.server.host}:{cfg.server.port}  {status}")
    problems += status.startswith(("UNREACH", "FAIL", "TLS up"))

    areas = list(cfg.areas)
    loc = cfg.location
    have_fixed = loc.lat is not None
    from .feeds import Area
    got_fix = False
    if cfg.gpsd.enabled:
        gps = GpsdClient(cfg.gpsd.host, cfg.gpsd.port, cfg.gpsd.max_age)
        gps.start()
        if gps.wait_for_fix(8):
            fix = gps.fix
            areas.append(Area("gpsd", fix.lat, fix.lon, cfg.gpsd.radius_km))
            print(f"gpsd      : {cfg.gpsd.host}:{cfg.gpsd.port}  fix {fix.lat:.5f}, {fix.lon:.5f}")
            got_fix = True
        elif have_fixed:
            print(f"gpsd      : {cfg.gpsd.host}:{cfg.gpsd.port}  no fix (not reachable, or no satellites): using the fixed location")
        else:
            print(f"gpsd      : {cfg.gpsd.host}:{cfg.gpsd.port}  NO FIX (not reachable, or no satellites) and no fixed [location] set")
            problems += 1
        gps.stop()
    if have_fixed:
        print(f"Location  : {loc.lat:.5f}, {loc.lon:.5f}  ({loc.radius_km:.0f} km)  "
              + ("standby, GPS is in use" if got_fix else "in use"))
        if not got_fix:
            areas.append(Area(loc.name, loc.lat, loc.lon, loc.radius_km))
    print(f"Areas     : {', '.join(f'{a.name} ({a.radius_km:.0f} km)' for a in areas) or 'none'}")

    print("\nFeeds:")
    http = Http()
    for st in plan.statuses:
        line = f"  {st.name:9} {'ready  ' if st.ready else 'skipped'}  {st.detail}"
        if st.ready and probe and areas:
            feed = REGISTRY[st.name](http, cfg.feeds.get(st.name, {}))
            line += f"  ->  {_probe(feed, areas, probe_seconds)}"
        print(line)
    if not plan.enabled:
        problems += 1
    if probe and not areas:
        print("  (no area available, so feeds were not probed)")
    print("\n" + ("All good." if not problems else f"{problems} problem(s) found."))
    return 1 if problems else 0

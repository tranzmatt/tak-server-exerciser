import asyncio
import io
import threading
import time
import xml.etree.ElementTree as ET
import zipfile
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, HTTPServer

from google.transit import gtfs_realtime_pb2

from tak_traffic_sim import cli, transit


def make_feed(now=None):
    now = int(now or time.time())
    feed = gtfs_realtime_pb2.FeedMessage()
    feed.header.gtfs_realtime_version = "2.0"
    feed.header.timestamp = now

    def add(eid, vid, label, route, lat, lon, ts, bearing=None, speed=None):
        e = feed.entity.add()
        e.id = eid
        v = e.vehicle
        v.vehicle.id = vid
        v.vehicle.label = label
        v.trip.route_id = route
        v.position.latitude = lat
        v.position.longitude = lon
        if bearing is not None:
            v.position.bearing = bearing
        if speed is not None:
            v.position.speed = speed
        v.timestamp = ts

    add("1", "1203", "1203", "R1", 39.5095, -76.1641, now - 10, 90.0, 8.5)   # Aberdeen
    add("2", "1207", "1207", "R2", 39.5359, -76.3483, now - 30)              # Bel Air
    add("3", "1299", "1299", "R1", 39.5, -76.2, now - 3600)                  # old report
    e = feed.entity.add()  # trip update only, no position
    e.id = "4"
    e.trip_update.trip.trip_id = "t"
    return feed.SerializeToString()


def make_static():
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr("routes.txt", "﻿route_id,route_short_name,route_long_name\n"
                                  "R1,1,Aberdeen Route\nR2,,Bel Air Shuttle\n")
    return buf.getvalue()


def test_parse_vehicle_positions():
    fixes = transit.parse_vehicle_positions(make_feed())
    assert [f.vehicle_id for f in fixes] == ["1203", "1207", "1299"]
    f = fixes[0]
    assert (f.route_id, f.bearing, round(f.speed, 1)) == ("R1", 90.0, 8.5)
    assert fixes[1].bearing is None and fixes[1].speed is None


def test_route_names():
    assert transit.load_route_names(make_static()) == {"R1": "1", "R2": "Bel Air Shuttle"}


def test_select_fixes():
    fixes = transit.parse_vehicle_positions(make_feed(now=1_000_000))
    kept = transit.select_fixes(fixes, now=1_000_000, max_age=600, center=None, radius_m=0)
    assert [f.vehicle_id for f in kept] == ["1203", "1207"]
    near_aberdeen = transit.select_fixes(fixes, now=1_000_000, max_age=0,
                                         center=(39.51, -76.16), radius_m=5000)
    assert [f.vehicle_id for f in near_aberdeen] == ["1203", "1299"]


def test_fix_to_cot():
    now = datetime(2026, 1, 1, tzinfo=timezone.utc)
    fix = transit.parse_vehicle_positions(make_feed(now=now.timestamp()))[0]
    ev = ET.fromstring(transit.fix_to_cot(
        fix, agency="LINK", uid_prefix="TRANSIT-LINK", cot_type="a-n-G-E-V-C",
        stale_seconds=120, route_names={"R1": "1"}, now=now))
    assert ev.get("uid") == "TRANSIT-LINK-1203"
    assert ev.get("stale") == "2026-01-01T00:02:00.000Z"
    assert ev.find("detail/contact").get("callsign") == "LINK 1 #1203"
    assert ev.find("detail/track").get("course") == "90.0"
    assert "reported 10s ago" in ev.find("detail/remarks").text
    assert abs(float(ev.find("point").get("lat")) - 39.5095) < 1e-5  # float32 in GTFS-RT


def test_harford_preset():
    a = transit.AGENCIES["harford"]
    assert a.feed.startswith("https://") and a.static.endswith(".zip")


def test_end_to_end(monkeypatch, tmp_path):
    """Fake GTFS-RT server -> tak-transit worker -> fake TAK Server."""
    monkeypatch.setenv("XDG_CACHE_HOME", str(tmp_path))

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            body = make_feed() if "vehicle" in self.path else make_static()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *a):
            pass

    http = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=http.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{http.server_port}"

    async def scenario():
        received, clients = bytearray(), []

        async def handle(reader, writer):
            clients.append(writer)
            while chunk := await reader.read(65536):
                received.extend(chunk)

        tak = await asyncio.start_server(handle, "127.0.0.1", 0)
        port = tak.sockets[0].getsockname()[1]
        args = transit.build_parser().parse_args(
            ["-u", f"tcp://127.0.0.1:{port}", "--feed", f"{base}/vehiclePositions",
             "--name", "LINK", "-i", "0.5"])
        cfg = cli.load_config(args, environ={}, section=transit.SECTION,
                              defaults=transit.TRANSIT_DEFAULTS,
                              extra_keys=("feed", "name", "max_age", "cot_type"))
        cfg["PYTAK_NO_HELLO"] = "1"
        names = transit.fetch_route_names(f"{base}/google_transit.zip")
        await cli.run_worker(cfg, lambda q: transit.TransitWorker(
            q, cfg, agency="LINK", feed_url=cfg["feed"], route_names=names, center=None),
            duration=1.3)
        await asyncio.sleep(0.2)
        tak.close()
        for w in clients:
            w.close()
        await tak.wait_closed()
        return bytes(received)

    data = asyncio.run(scenario())
    http.shutdown()
    events = [ET.fromstring(b"<event" + p) for p in data.split(b"<event")[1:]]
    calls = {e.find("detail/contact").get("callsign") for e in events}
    assert calls == {"LINK 1 #1203", "LINK Bel Air Shuttle #1207"}
    assert len(events) >= 4  # at least two polls


def test_main_requires_feed(capsys):
    assert transit.main(["--dry-run"]) == 2
    assert "--agency or --feed" in capsys.readouterr().err

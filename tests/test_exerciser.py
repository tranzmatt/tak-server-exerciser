import asyncio
import json
import threading
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from tak_traffic_sim import exerciser
from tak_traffic_sim.location import Location, follow_task, position_of

from test_adsb_tomtom import CRASH, JAM, READSB
from test_transit import make_feed, make_static


def cfg_for(argv, environ=None):
    args = exerciser.build_parser().parse_args(argv)
    return exerciser.build_config(args, environ=environ or {})


def ping(uid, callsign, lat, lon):
    return (f'<event version="2.0" uid="{uid}" type="a-f-G-U-C" how="h-e" time="x" start="x" '
            f'stale="x"><point lat="{lat}" lon="{lon}" hae="0" ce="9" le="9"/>'
            f'<detail><contact callsign="{callsign}"/></detail></event>').encode()


def test_position_of():
    assert position_of(ping("ANDROID-1", "Alpha", 27.9, -82.4), "alpha") == (27.9, -82.4)
    assert position_of(ping("ANDROID-1", "Alpha", 27.9, -82.4), "android-1") == (27.9, -82.4)
    assert position_of(ping("ANDROID-1", "Alpha", 27.9, -82.4), "bravo") is None
    assert position_of(ping("X", "Alpha", 0, 0), "alpha") is None
    assert position_of(b"<event", "alpha") is None


def test_location_recenter():
    async def go():
        loc = Location(recenter_m=1000)
        assert not loc.ready.is_set() and loc.version == 0
        assert loc.update(27.95, -82.46)
        assert loc.version == 1 and loc.ready.is_set()
        assert not loc.update(27.951, -82.46)  # ~110 m: same area
        assert loc.version == 1 and loc.lat == 27.951
        assert loc.update(27.97, -82.46)  # ~2 km
        assert loc.version == 2
    asyncio.run(go())


def test_follow_task():
    async def go():
        loc, q = Location(), asyncio.Queue()
        task = asyncio.ensure_future(follow_task(loc, q, "Alpha"))
        await q.put(ping("B", "Bravo", 1, 1))
        await q.put(ping("A", "Alpha", 27.9, -82.4))
        await asyncio.wait_for(loc.ready.wait(), 2)
        task.cancel()
        return loc.lat, loc.lon
    assert asyncio.run(go()) == (27.9, -82.4)


@pytest.mark.parametrize("argv,error", [
    (["--lat", "1", "--lon", "1"], "nothing to do"),
    (["--adsb-lol"], "no location"),
    (["--adsb-lol", "--gpsd", "--follow", "A"], "choose one location"),
    (["--tomtom", "--lat", "1", "--lon", "1"], "needs a key"),
])
def test_plan_errors(argv, error):
    assert any(error in e for e in exerciser.plan(cfg_for(argv))["errors"])


def test_plan_ok():
    p = exerciser.plan(cfg_for(
        ["--gpsd", "--adsb-local", "http://x/aircraft.json", "--tomtom", "-n", "5",
         "--transit", "harford"], environ={"TOMTOM_API_KEY": "k"}))
    assert p["errors"] == [] and p["location"] == "gpsd"
    assert set(p["sources"]) == {"adsb", "tomtom", "sim", "transit"}


class Feeds:
    """A fake web server for aircraft.json, TomTom, and GTFS feeds."""

    def __init__(self):
        self.tomtom_calls = 0
        feeds = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                if "aircraft" in self.path:
                    body = json.dumps(READSB).encode()
                elif "incidentDetails" in self.path:
                    feeds.tomtom_calls += 1
                    # The crash clears after the first poll.
                    inc = [JAM, CRASH] if feeds.tomtom_calls == 1 else [JAM]
                    body = json.dumps({"incidents": inc}).encode()
                elif "vehicle" in self.path:
                    body = make_feed()
                else:
                    body = make_static()
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *a):
                pass

        self.http = HTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=self.http.serve_forever, daemon=True).start()
        self.base = f"http://127.0.0.1:{self.http.server_port}"


async def fake_tak(on_connect=None):
    received, clients = bytearray(), []

    async def handle(reader, writer):
        clients.append(writer)
        if on_connect:
            writer.write(on_connect)
            await writer.drain()
        while chunk := await reader.read(65536):
            received.extend(chunk)

    server = await asyncio.start_server(handle, "127.0.0.1", 0)
    return server, received, clients


def events_of(data):
    return [ET.fromstring(b"<event" + p) for p in data.split(b"<event")[1:]]


def test_end_to_end_all_sources(monkeypatch, tmp_path):
    monkeypatch.setenv("XDG_CACHE_HOME", str(tmp_path))
    feeds = Feeds()
    monkeypatch.setattr(exerciser.tomtom, "API_URL", f"{feeds.base}/incidentDetails")

    async def scenario():
        server, received, clients = await fake_tak()
        port = server.sockets[0].getsockname()[1]
        cfg = cfg_for([
            "-u", f"tcp://127.0.0.1:{port}", "--lat", "27.95", "--lon", "-82.46",
            "--radius", "30000",
            "--adsb-local", f"{feeds.base}/data/aircraft.json", "--adsb-interval", "0.5",
            "--tomtom", "--tomtom-key", "k", "--tomtom-interval", "0.6",
            "-n", "3", "--transit-feed", f"{feeds.base}/vehiclePositions",
            "--transit-static", f"{feeds.base}/gtfs.zip", "--transit-name", "LINK",
        ])
        cfg["PYTAK_NO_HELLO"] = "1"
        p = exerciser.plan(cfg)
        assert not p["errors"]
        await exerciser.serve(cfg, p, duration=2.0, seed=1)
        await asyncio.sleep(0.2)
        server.close()
        for w in clients:
            w.close()
        await server.wait_closed()
        return bytes(received)

    events = events_of(asyncio.run(scenario()))
    uids = {e.get("uid") for e in events}
    assert {"ICAO-a1b2c3", "ICAO-2d0001"} <= uids and "ICAO-abcdef" not in uids  # radius
    assert {"TRAFFIC-SIM-CAR-001", "TRAFFIC-SIM-CAR-003"} <= uids
    jam = exerciser.tomtom.incident_uid(JAM)
    crash = exerciser.tomtom.incident_uid(CRASH)
    assert {jam, jam + "-line", crash} <= uids
    deletes = [e.find("detail/link").get("uid") for e in events if e.get("type") == "t-x-d-d"]
    assert deletes == [crash]  # cleared incident removed once, jam stays
    # Transit: Harford test buses are ~65 km away; outside --radius, so filtered.
    assert not any(u.startswith("TRANSIT-") for u in uids)


def test_end_to_end_follow(monkeypatch):
    """The sim centers on a user whose position the server sends us."""

    async def scenario():
        server, received, clients = await fake_tak(
            on_connect=ping("ANDROID-9", "Bravo", 39.51, -76.16))
        port = server.sockets[0].getsockname()[1]
        cfg = cfg_for(["-u", f"tcp+wo://127.0.0.1:{port}", "--follow", "bravo", "-n", "2",
                       "--sim-radius", "500",
                       # Unreachable feed: the transit worker must only warn.
                       "--transit-feed", "http://127.0.0.1:9/vehiclePositions"])
        cfg["PYTAK_NO_HELLO"] = "1"
        cfg["COT_URL"] = cfg["COT_URL"].replace("+wo", "")  # as main() does
        p = exerciser.plan(cfg)
        assert p["location"] == "follow"
        await exerciser.serve(cfg, p, duration=1.5, seed=2)
        server.close()
        for w in clients:
            w.close()
        await server.wait_closed()
        return bytes(received)

    sims = [e for e in events_of(asyncio.run(scenario())) if e.get("uid", "").startswith("TRAFFIC")]
    assert sims
    for e in sims:
        assert abs(float(e.find("point").get("lat")) - 39.51) < 0.01


def test_adsb_lol_results_reused_between_polls(monkeypatch):
    calls = []

    def fake_get(url, timeout=30.0):
        calls.append(url)
        return json.dumps({"ac": READSB["aircraft"][:2]}).encode()

    monkeypatch.setattr(exerciser, "http_get", fake_get)

    async def go():
        cfg = cfg_for(["--dry-run", "--lat", "27.95", "--lon", "-82.46", "--adsb-lol",
                       "--radius", "30000"])
        loc = Location(27.95, -82.46)
        w = exerciser.AdsbWorker(asyncio.Queue(), cfg, loc, local_url="", use_lol=True)
        return [await w.poll_once() for _ in range(3)]

    assert asyncio.run(go()) == [2, 2, 2]
    assert len(calls) == 1  # only the first poll hit adsb.lol

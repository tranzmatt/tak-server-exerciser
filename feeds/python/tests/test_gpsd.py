import json
import socket
import threading
import time
import unittest

from tak_feeds.config import parse_config, ConfigError
from tak_feeds.exerciser import Exerciser
from tak_feeds.feeds import Area
from tak_feeds.config import Config, GpsdConfig, IdentityConfig, RunConfig
from tak_feeds.gpsd import GpsdClient, parse_tpv
from tak_feeds.transport import StdoutSink


class ParseTests(unittest.TestCase):
    def test_tpv_with_fix(self):
        fix = parse_tpv({"class": "TPV", "mode": 3, "lat": 27.95, "lon": -82.46, "altHAE": 10.5,
                         "speed": 1.2, "track": 90.0})
        self.assertEqual((fix.lat, fix.lon, fix.hae, fix.speed_ms, fix.track), (27.95, -82.46, 10.5, 1.2, 90.0))

    def test_rejects_no_fix_and_other_classes(self):
        self.assertIsNone(parse_tpv({"class": "TPV", "mode": 1}))
        self.assertIsNone(parse_tpv({"class": "TPV", "mode": 3, "lat": 95, "lon": 0}))
        self.assertIsNone(parse_tpv({"class": "SKY", "mode": 3, "lat": 1, "lon": 1}))
        self.assertIsNone(parse_tpv({"class": "TPV", "mode": 2}))


class FakeGpsd:
    def __init__(self, lines):
        self.lines, self.got = lines, b""
        self.sock = socket.socket(); self.sock.bind(("127.0.0.1", 0)); self.sock.listen(1)
        self.port = self.sock.getsockname()[1]
        threading.Thread(target=self._serve, daemon=True).start()

    def _serve(self):
        conn, _ = self.sock.accept()
        self.got = conn.recv(200)
        for line in self.lines:
            conn.sendall(json.dumps(line).encode() + b"\n")
        time.sleep(2)
        conn.close(); self.sock.close()


class ClientTests(unittest.TestCase):
    def test_reads_stream_and_sends_watch(self):
        srv = FakeGpsd([{"class": "VERSION"}, {"class": "TPV", "mode": 1},
                        {"class": "TPV", "mode": 3, "lat": 27.9506, "lon": -82.4572}])
        gps = GpsdClient("127.0.0.1", srv.port)
        gps.start()
        self.addCleanup(gps.stop)
        self.assertTrue(gps.wait_for_fix(5))
        self.assertEqual((gps.fix.lat, gps.fix.lon), (27.9506, -82.4572))
        self.assertIn(b"WATCH", srv.got)

    def test_stale_fix_ignored(self):
        gps = GpsdClient(max_age=0.05)
        gps._fix = parse_tpv({"class": "TPV", "mode": 3, "lat": 1, "lon": 1})
        time.sleep(0.1)
        self.assertIsNone(gps.fix)


class ExerciserGpsTests(unittest.TestCase):
    def test_area_follows_fix_and_pli_uses_it(self):
        import io

        class Gps:
            fix = parse_tpv({"class": "TPV", "mode": 3, "lat": 27.95, "lon": -82.46, "speed": 2.0, "track": 45.0})

        class Http:
            urls = []
            def get_json(self, url, params=None):
                self.urls.append(url)
                return {"ac": []}

        http, out = Http(), io.StringIO()
        cfg = Config(areas=[], gpsd=GpsdConfig(enabled=True, radius_km=100), run=RunConfig(send_rate=0),
                     identity=IdentityConfig(), feeds={"adsb": {}})
        Exerciser(cfg, StdoutSink(out), http, once=True, gps=Gps()).run()
        self.assertIn("/27.9500/-82.4600/54", http.urls[0])
        self.assertIn('lat="27.950000"', out.getvalue())
        self.assertIn('course="45.0"', out.getvalue())

    def test_waits_without_fix(self):
        class Gps:
            fix = None
        class Http:
            def get_json(self, *a, **k):
                raise AssertionError("must not poll without an area")
        cfg = Config(areas=[], gpsd=GpsdConfig(enabled=True), run=RunConfig(send_rate=0),
                     identity=IdentityConfig(), feeds={"adsb": {}})
        ex = Exerciser(cfg, StdoutSink(open("/dev/null", "w")), Http(), once=True, gps=Gps())
        ex.run()
        self.assertEqual(sum(ex.sent.values()), 0)

    def test_config_needs_area_or_gpsd(self):
        with self.assertRaises(ConfigError):
            parse_config({})
        self.assertEqual(parse_config({"gpsd": {"enabled": True}}).areas, [])


if __name__ == "__main__":
    unittest.main()

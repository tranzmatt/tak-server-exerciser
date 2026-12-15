import json
import unittest
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

from tak_feeds.config import ConfigError, parse_config
from tak_feeds.cot import CotEvent
from tak_feeds.feeds import REGISTRY, Area
from tak_feeds.geo import bbox, geometry_center, haversine_km

FIX = Path(__file__).parent / "fixtures"
DC = Area("dc", 38.9, -77.0, 150)


def fixture(name):
    return json.loads((FIX / f"{name}.json").read_text())


class FakeHttp:
    def __init__(self, payload):
        self.payload, self.calls = payload, []

    def get_json(self, url, params=None):
        self.calls.append((url, params))
        return self.payload


class CotTests(unittest.TestCase):
    def test_xml_shape(self):
        now = datetime(2026, 1, 2, 3, 4, 5, 678000, tzinfo=timezone.utc)
        ev = CotEvent("u1", "a-n-A-C-F", 38.9, -77.0, hae=100, callsign="X<&>", remarks="r",
                      course=370, speed_ms=5, stale_seconds=60)
        raw = ev.to_xml(now)
        self.assertFalse(raw.startswith(b"<?xml"))
        root = ET.fromstring(raw)
        self.assertEqual(root.attrib["time"], "2026-01-02T03:04:05.678Z")
        self.assertEqual(root.attrib["stale"], "2026-01-02T03:05:05.678Z")
        self.assertEqual(root.find("detail/contact").attrib["callsign"], "X<&>")
        self.assertEqual(root.find("detail/track").attrib["course"], "10.0")

    def test_bad_coordinates_rejected(self):
        with self.assertRaises(ValueError):
            CotEvent("u", "a-n-A", 91, 0)


class GeoTests(unittest.TestCase):
    def test_haversine(self):
        self.assertAlmostEqual(haversine_km(0, 0, 0, 1), 111.19, delta=0.1)

    def test_bbox_contains_center(self):
        a, b, c, d = bbox(38.9, -77.0, 100)
        self.assertTrue(a < -77.0 < c and b < 38.9 < d)

    def test_geometry_center(self):
        poly = fixture("nws")["features"][1]["geometry"]
        self.assertEqual(geometry_center(poly), (38.5, -76.5))
        self.assertIsNone(geometry_center(None))


class FeedTests(unittest.TestCase):
    def test_adsb(self):
        http = FakeHttp(fixture("adsb"))
        evs = {e.uid: e for e in REGISTRY["adsb"](http).fetch([DC])}
        self.assertEqual(set(evs), {"exerciser-adsb-a6e376", "exerciser-adsb-abc123"})
        jet = evs["exerciser-adsb-a6e376"]
        self.assertEqual(jet.callsign, "JIA5284")
        self.assertEqual(jet.type, "a-n-A-C-F")
        self.assertAlmostEqual(jet.hae, 25025 * 0.3048, places=1)
        self.assertAlmostEqual(jet.speed_ms, 449.7 * 0.514444, places=1)
        heli = evs["exerciser-adsb-abc123"]
        self.assertEqual(heli.type, "a-n-A-C-H")
        self.assertEqual(heli.callsign, "N1HELO")
        self.assertIn("EMERGENCY general", heli.remarks)
        self.assertIn("/38.9000/-77.0000/81", http.calls[0][0])  # 150 km ~ 81 nm

    def test_adsb_radius_clamped_and_deduped(self):
        http = FakeHttp(fixture("adsb"))
        evs = REGISTRY["adsb"](http).fetch([Area("a", 1, 1, 9999), Area("b", 1, 1, 9999)])
        self.assertTrue(http.calls[0][0].endswith("/250"))
        self.assertEqual(len(evs), 2)

    def test_usgs_filters_to_area(self):
        evs = REGISTRY["usgs"](FakeHttp(fixture("usgs"))).fetch([DC])
        self.assertEqual([e.uid for e in evs], ["exerciser-usgs-us1"])
        self.assertEqual(evs[0].hae, -10000.0)
        self.assertEqual(evs[0].callsign, "M2.7 quake")
        everything = REGISTRY["usgs"](FakeHttp(fixture("usgs")), {"filter_to_areas": False}).fetch([DC])
        self.assertEqual(len(everything), 2)

    def test_eonet(self):
        http = FakeHttp(fixture("eonet"))
        evs = REGISTRY["eonet"](http).fetch([DC])
        self.assertEqual([e.uid for e in evs], ["exerciser-eonet-EONET_1"])
        self.assertIn("1560.0 acres", evs[0].remarks)
        self.assertEqual(http.calls[0][1]["status"], "open")


class ConfigTests(unittest.TestCase):
    base = {"area": [{"name": "a", "lat": 1, "lon": 2, "radius_km": 10}]}

    def test_ok_and_path_resolution(self):
        cfg = parse_config({**self.base, "server": {"p12_file": "c/x.p12"}}, Path("/etc/x"))
        self.assertEqual(cfg.server.p12_file, "/etc/x/c/x.p12")
        self.assertEqual(cfg.areas[0].radius_km, 10)

    def test_errors(self):
        for raw in (
            {},                                                         # no areas
            {**self.base, "server": {"bogus": 1}},                      # unknown key
            {**self.base, "server": {"protocol": "udp"}},
            {**self.base, "server": {"cert_file": "a"}},                # cert without key
            {**self.base, "server": {"p12_file": "a", "cert_file": "b", "key_file": "c"}},
            {"area": [{"lat": 99, "lon": 0}]},
        ):
            with self.subTest(raw=raw), self.assertRaises(ConfigError):
                parse_config(raw)


if __name__ == "__main__":
    unittest.main()

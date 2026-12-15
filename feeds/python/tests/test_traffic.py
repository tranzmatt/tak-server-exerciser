import json
import os
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest import mock

from tak_feeds.cot import CotEvent
from tak_feeds.config import Config, IdentityConfig, RunConfig
from tak_feeds.exerciser import Exerciser
from tak_feeds.feeds import REGISTRY, Area
from tak_feeds.http import redact
from tak_feeds.transport import StdoutSink

FIX = Path(__file__).parent / "fixtures"
TAMPA = Area("tampa", 27.95, -82.45, 40)
SECRET = "s3cr3t-key-123"


class Http:
    def __init__(self, payload):
        self.payload, self.calls = payload, []

    def get_json(self, url, params=None):
        self.calls.append(params)
        return self.payload


def feed(opts=None, payload=None):
    http = Http(payload if payload is not None else json.loads((FIX / "tomtom.json").read_text()))
    with mock.patch.dict(os.environ, {"TOMTOM_API_KEY": SECRET}):
        return REGISTRY["traffic"](http, opts), http


class TrafficTests(unittest.TestCase):
    def test_events(self):
        f, http = feed()
        evs = {e.uid: e for e in f.fetch([TAMPA])}
        # cl1/cl2 are the same closure reported once per direction: only cl1 (smallest uid) is kept
        self.assertEqual(set(evs), {"exerciser-traffic-abc1", "exerciser-traffic-pt1",
                                    "exerciser-traffic-rw1", "exerciser-traffic-cl1"})
        self.assertEqual(evs["exerciser-traffic-cl1"].callsign, "[CLOSED] Franklin St \u2013 Court St")
        jam = evs["exerciser-traffic-abc1"]
        self.assertEqual(jam.callsign, "[JAM] I-275 +7min")
        self.assertEqual((jam.lat, jam.lon), (27.91, -82.49))           # middle vertex
        self.assertIn("Queuing traffic", jam.remarks)
        self.assertIn("Exit 40 to Exit 42", jam.remarks)
        self.assertIn("2.0 mi affected", jam.remarks)
        self.assertIn("severity major", jam.remarks)
        self.assertLessEqual(jam.stale_seconds, 900)
        self.assertEqual(evs["exerciser-traffic-rw1"].callsign, "[WORKS] US-301")
        ET.fromstring(jam.to_xml())

    def test_markers_are_coloured_by_category(self):
        from tak_feeds.geo import AMBER, MAGENTA, ORANGE, RED, YELLOW
        f, _ = feed()
        evs = {e.uid: e for e in f.fetch([TAMPA])}
        self.assertEqual(evs["exerciser-traffic-abc1"].color, RED)        # major jam
        self.assertEqual(evs["exerciser-traffic-cl1"].color, RED)         # road closed
        self.assertEqual(evs["exerciser-traffic-rw1"].color, YELLOW)      # roadworks
        self.assertEqual(evs["exerciser-traffic-pt1"].color, MAGENTA)     # accident
        root = ET.fromstring(evs["exerciser-traffic-rw1"].to_xml())
        self.assertEqual(root.find("detail/color").attrib["argb"], str(YELLOW))
        self.assertEqual(root.find("detail/usericon").attrib["iconsetpath"], f"COT_MAPPING_SPOTMAP/b-m-p-s-m/{YELLOW}")
        plain = ET.fromstring(CotEvent("u", "a-n-A-C-F", 1, 1).to_xml())
        self.assertIsNone(plain.find("detail/color"))                     # uncoloured events are unchanged

    def test_label_styles(self):
        def title(opts):
            f, _ = feed(opts)
            return {e.uid: e for e in f.fetch([TAMPA])}["exerciser-traffic-abc1"].callsign
        self.assertEqual(title({}), "[JAM] I-275 +7min")                               # default: plain text tag
        self.assertEqual(title({"label_style": "none"}), "Traffic jam I-275 +7min")
        emoji = title({"label_style": "emoji"})
        self.assertEqual(emoji, "\U0001F697 Traffic jam I-275 +7min")
        self.assertEqual(title({"emoji": True}), emoji)                               # older option still works
        raw = feed({"label_style": "emoji"})[0].fetch([TAMPA])[0].to_xml()
        self.assertIn("\U0001F697".encode("utf-8"), raw)                              # emoji survive the XML
        with self.assertRaises(ValueError):
            feed({"label_style": "fancy"})

    def test_filters(self):
        f, _ = feed({"min_magnitude": 2})
        self.assertEqual({e.uid for e in f.fetch([TAMPA])}, {"exerciser-traffic-abc1", "exerciser-traffic-cl1"})
        f, _ = feed({"skip_categories": [6, 8, 9]})
        self.assertEqual([e.uid for e in f.fetch([TAMPA])], ["exerciser-traffic-pt1"])

    def test_request_params_and_tiling(self):
        f, http = feed()
        f.fetch([TAMPA])
        self.assertEqual(len(http.calls), 1)                              # 80 km box: one request
        west, south, east, north = map(float, http.calls[0]["bbox"].split(","))
        self.assertTrue(west < -82.45 < east and south < 27.95 < north)
        self.assertEqual(http.calls[0]["timeValidityFilter"], "present")
        big, http = feed({"radius_km": 150})
        big.fetch([Area("big", 27.95, -82.45, 150)])
        self.assertEqual(len(http.calls), 16)                             # 4 x 4 tiles of <= 90 km
        for c in http.calls:
            w, s, e, n = map(float, c["bbox"].split(","))
            self.assertLess((e - w) * 111 * 0.88 * (n - s) * 111, 10000)

    def test_dedup_and_cap(self):
        f, _ = feed({"max_entities": 2})
        self.assertEqual(len(f.fetch([TAMPA])), 2)
        self.assertEqual(len(feed({"max_entities": 2})[0].fetch([TAMPA])), 2)

    def test_missing_key_is_clear_error(self):
        with mock.patch.dict(os.environ, {}, clear=True), self.assertRaises(ValueError) as cm:
            REGISTRY["traffic"](Http({}))
        self.assertIn("TOMTOM_API_KEY", str(cm.exception))

    def test_default_run_skips_traffic_without_key(self):
        cfg = Config(areas=[TAMPA], run=RunConfig(send_rate=0), identity=IdentityConfig(send_pli=False))
        with mock.patch.dict(os.environ, {}, clear=True):
            names = [x.name for x in Exerciser(cfg, StdoutSink(open("/dev/null", "w")), Http({})).feeds]
        self.assertNotIn("traffic", names)
        self.assertIn("adsb", names)
        cfg.feeds = {"traffic": {}, "adsb": {}}                           # explicit request: skipped with a warning...
        with mock.patch.dict(os.environ, {}, clear=True):
            names = [x.name for x in Exerciser(cfg, StdoutSink(open("/dev/null", "w")), Http({})).feeds]
            self.assertEqual(names, ["adsb"])
            with self.assertRaises(ValueError):                           # ...or an error with strict
                Exerciser(cfg, StdoutSink(open("/dev/null", "w")), Http({}), strict=True)

    def test_key_is_redacted(self):
        url = f"https://api.tomtom.com/x?bbox=1,2,3,4&key={SECRET}&fields=a"
        self.assertNotIn(SECRET, redact(url))
        self.assertIn("key=***", redact(url))
        self.assertNotIn(SECRET, redact(f"https://x/y?a=1&API_KEY={SECRET}"))


if __name__ == "__main__":
    unittest.main()

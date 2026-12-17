import json
import unittest
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

from tak_feeds.feeds import REGISTRY, Area
from tak_feeds.geo import argb, destination, haversine_km, outer_rings, point_in_ring, simplify_ring

FIX = Path(__file__).parent / "fixtures"
TAMPA = Area("tampa", 27.95, -82.45, 100)


def square(lat, lon, half):
    return [[lon - half, lat - half], [lon + half, lat - half], [lon + half, lat + half],
            [lon - half, lat + half], [lon - half, lat - half]]


class Router:
    """Fake HTTP: returns the response whose key is a substring of the URL."""

    def __init__(self, routes):
        self.routes, self.calls = routes, []

    def get_json(self, url, params=None):
        self.calls.append((url, params))
        for key, val in self.routes.items():
            if key in url:
                if isinstance(val, Exception):
                    raise val
                return val
        raise AssertionError(f"unexpected url {url}")


class GeoTests(unittest.TestCase):
    def test_destination_roundtrip(self):
        lat, lon = destination(27.95, -82.45, 90, 100)
        self.assertAlmostEqual(haversine_km(27.95, -82.45, lat, lon), 100, delta=0.2)

    def test_outer_rings_collection(self):
        g = {"type": "GeometryCollection", "geometries": [
            {"type": "MultiPolygon", "coordinates": [[square(1, 1, 1)], [square(5, 5, 1)]]},
            {"type": "Polygon", "coordinates": [square(9, 9, 1)]}]}
        self.assertEqual(len(outer_rings(g)), 3)
        self.assertEqual(outer_rings(None), [])

    def test_point_in_ring_and_simplify(self):
        self.assertTrue(point_in_ring(1, 1, square(1, 1, 0.5)))
        self.assertFalse(point_in_ring(3, 3, square(1, 1, 0.5)))
        big = [[i / 100, (i * i % 7) / 10] for i in range(200)] + [[0, 0]]
        self.assertEqual(len(simplify_ring(big, 40)), 40)

    def test_argb_signed(self):
        self.assertEqual(argb(255, 255, 0, 0), -65536)
        self.assertEqual(argb(60, 0, 0, 0), 60 << 24)


class NwsTests(unittest.TestCase):
    def alert(self, **props):
        base = {"id": "urn:1", "event": "Flood Watch", "headline": "H", "areaDesc": "A", "severity": "Severe",
                "urgency": "Expected", "expires": "2026-12-14T19:00:00-05:00",
                "affectedZones": ["https://api.weather.gov/zones/forecast/FLZ001",
                                  "https://api.weather.gov/zones/forecast/FLZ002",
                                  "https://api.weather.gov/zones/forecast/FLZ003"]}
        return {"id": "x", "geometry": None, "properties": {**base, **props}}

    def routes(self):
        return {
            "alerts/active": {"features": [self.alert()]},
            "FLZ001": {"geometry": {"type": "Polygon", "coordinates": [square(27.9, -82.4, 0.2)]}},   # contains area
            "FLZ002": {"geometry": {"type": "GeometryCollection", "geometries": [
                {"type": "MultiPolygon", "coordinates": [[square(28.3, -82.2, 0.1)]]}]}},               # nearby
            "FLZ003": {"geometry": {"type": "Polygon", "coordinates": [square(45, -100, 0.2)]}},       # far away
        }

    def test_zone_alert_becomes_shapes_and_marker(self):
        http = Router(self.routes())
        feed = REGISTRY["nws"](http)
        evs = feed.fetch([TAMPA])
        marker = [e for e in evs if e.type == "b-m-p-s-m"]
        shapes = [e for e in evs if e.type == "u-d-f"]
        self.assertEqual(len(marker), 1)                 # deduped across the 7 sample points
        self.assertEqual(len(shapes), 2)                 # far zone dropped
        self.assertAlmostEqual(marker[0].lat, 27.9, places=1)   # nearest (containing) zone
        self.assertEqual(shapes[0].stroke_color, argb(255, 255, 140, 0))  # Severe = orange
        self.assertEqual(len({e.uid for e in evs}), 3)
        n_alert_calls = sum("alerts/active" in c[0] for c in http.calls)
        self.assertEqual(n_alert_calls, 8)                  # 7 points and the national list
        feed.fetch([TAMPA])                              # zones are cached
        self.assertEqual(sum("FLZ001" in c[0] for c in http.calls), 1)

    def test_shape_xml(self):
        shape = REGISTRY["nws"](Router(self.routes())).fetch([TAMPA])[1]
        root = ET.fromstring(shape.to_xml())
        self.assertEqual(root.attrib["type"], "u-d-f")
        links = root.findall("detail/link")
        self.assertGreaterEqual(len(links), 3)
        self.assertEqual(links[0].attrib["point"], links[-1].attrib["point"])   # open ring = unfilled line in TAKX
        lat, lon = map(float, links[0].attrib["point"].split(","))
        self.assertTrue(27 < lat < 29 and -83 < lon < -82)
        self.assertEqual(root.find("detail/strokeColor").attrib["value"], str(argb(255, 255, 140, 0)))
        self.assertIsNotNone(root.find("detail/fillColor"))

    def test_island_fragments_skipped(self):
        r = self.routes()
        r["FLZ002"] = {"geometry": {"type": "Polygon", "coordinates": [square(27.9, -82.3, 0.001)]}}
        shapes = [e for e in REGISTRY["nws"](Router(r)).fetch([TAMPA]) if e.type == "u-d-f"]
        self.assertEqual(len(shapes), 1)

    def test_each_zone_gets_its_largest_piece_before_any_small_one(self):
        r = self.routes()
        islands = [[square(27.95 + i * 0.01, -82.45, 0.02)] for i in range(7)]   # nearer than any other zone
        r["FLZ001"] = {"geometry": {"type": "MultiPolygon",
                                    "coordinates": islands + [[square(27.9, -82.1, 0.2)]]}}   # its mainland
        r["FLZ003"] = {"geometry": {"type": "Polygon", "coordinates": [square(28.4, -82.45, 0.2)]}}
        shapes = [e for e in REGISTRY["nws"](Router(r)).fetch([TAMPA]) if e.type == "u-d-f"]
        first_three = sorted((round(e.lat, 1), round(e.lon, 2)) for e in shapes[:3])
        self.assertEqual(first_three, [(27.9, -82.1), (28.3, -82.2), (28.4, -82.45)])
        self.assertEqual(len(shapes), 6)                                         # islands fill what is left

    def test_name_says_until_when_and_details_are_on_separate_lines(self):
        feed = REGISTRY["nws"](Router({}))
        now = datetime.fromisoformat("2026-12-14T18:00:00-05:00")

        def marker(**props):
            return feed.events_for(self.alert(affectedZones=[], **props), TAMPA, now)[0]

        ev = marker(ends="2026-12-16T19:00:00-05:00")        # the event's end, in the alert's own time zone
        self.assertEqual(ev.callsign, "Flood Watch until Wed 7 PM")
        self.assertEqual(ev.remarks, "severity Severe, urgency Expected, until Wed 7 PM\nH\nA")
        self.assertEqual(marker().callsign, "Flood Watch until Mon 7 PM")                  # no end: the expiry
        self.assertEqual(marker(ends="2026-12-15T00:30:00-05:00").callsign, "Flood Watch until Tue 12:30 AM")
        over = marker(expires="2026-12-14T12:00:00-05:00")                                # nothing ahead to say
        self.assertEqual(over.callsign, "Flood Watch")
        self.assertEqual(over.remarks, "severity Severe, urgency Expected\nH\nA")

    def test_own_geometry_and_no_shapes_option(self):
        poly = {"type": "Polygon", "coordinates": [square(27.95, -82.45, 0.3)]}
        a = self.alert(affectedZones=[])
        a["geometry"] = poly
        evs = REGISTRY["nws"](Router({"alerts/active": {"features": [a]}}), {"shapes": False}).fetch([TAMPA])
        self.assertEqual([e.type for e in evs], ["b-m-p-s-m"])

    def test_stale_from_expiry_and_fallback_position(self):
        feed = REGISTRY["nws"](Router({}))
        now = datetime.fromisoformat("2026-12-14T18:00:00-05:00")
        evs = feed.events_for(self.alert(affectedZones=[]), TAMPA, now)
        self.assertEqual(evs[0].stale_seconds, 3600)
        self.assertEqual((evs[0].lat, evs[0].lon), (TAMPA.lat, TAMPA.lon))

    def test_stale_lasts_until_the_later_of_expiry_and_end(self):
        feed = REGISTRY["nws"](Router({}))
        now = datetime.fromisoformat("2026-12-14T18:00:00-05:00")

        def stale(**times):
            return feed.events_for(self.alert(affectedZones=[], **times), TAMPA, now)[0].stale_seconds

        past, soon, later = "2026-12-14T12:00:00-05:00", "2026-12-14T19:00:00-05:00", "2026-12-14T20:00:00-05:00"
        self.assertEqual(stale(expires=past, ends=later), 7200)   # message expired, event still running
        self.assertEqual(stale(expires=later, ends=soon), 7200)
        self.assertEqual(stale(expires=None, ends=soon), 3600)
        self.assertEqual(stale(expires="not a date", ends=soon), 3600)
        self.assertEqual(stale(expires=past, ends=None), 1800)    # both passed but still active: the feed default
        self.assertEqual(stale(expires=past, ends=past), 1800)

    def test_all_queries_failing_raises(self):
        feed = REGISTRY["nws"](Router({"alerts/active": RuntimeError("offline")}))
        with self.assertRaises(RuntimeError):
            feed.fetch([TAMPA])

    def flood(self, ident, lat, lon):
        a = self.alert(id=ident, event="Flood Warning", affectedZones=[])
        a["geometry"] = {"type": "Polygon", "coordinates": [square(lat, lon, 0.03)]}
        return a

    def split(self, at_points, national):
        class Split(Router):
            def get_json(self, url, params=None):
                answer = at_points if params and "point" in params else national
                self.routes = {"alerts/active": answer}
                return super().get_json(url, params)
        return Split({})

    def test_alert_outlined_between_the_sample_points_comes_from_the_national_list(self):
        http = self.split({"features": []},
                          {"features": [self.flood("near", 28.15, -82.55), self.flood("far", 45, -100)]})
        evs = REGISTRY["nws"](http).fetch([TAMPA])
        self.assertEqual([e.type for e in evs], ["b-m-p-s-m", "u-d-f"])   # the near one only
        self.assertTrue(evs[0].callsign.startswith("Flood Warning"))
        self.assertEqual(len(http.calls), 8)

    def test_national_list_failing_keeps_what_the_points_found(self):
        http = self.split({"features": [self.flood("near", 28.15, -82.55)]}, RuntimeError("503"))
        self.assertEqual(len(REGISTRY["nws"](http).fetch([TAMPA])), 2)

    def test_no_point_answering_is_still_an_error(self):
        http = self.split(RuntimeError("400"), {"features": []})
        with self.assertRaises(RuntimeError):
            feed = REGISTRY["nws"](http)
            feed.fetch([TAMPA])

    def test_zone_failure_is_not_cached(self):
        r = self.routes(); r["FLZ001"] = RuntimeError("503")
        feed = REGISTRY["nws"](Router(r))
        feed.fetch([TAMPA])
        self.assertNotIn("https://api.weather.gov/zones/forecast/FLZ001", feed._zones)


class ObsTests(unittest.TestCase):
    def test_observation_event(self):
        obs = json.loads((FIX / "obs.json").read_text())
        feed = REGISTRY["nws_obs"](Router({}))
        now = datetime(2026, 12, 14, 23, 0, tzinfo=timezone.utc)
        ev = feed.to_event("KTPA", "Tampa Intl", 27.96, -82.54, obs["properties"], now)
        self.assertEqual(ev.callsign, "KTPA 75°F S 11kt")
        self.assertIn("29.78 inHg", ev.remarks)
        self.assertIn("vis 10 mi", ev.remarks)
        self.assertEqual(ev.hae, 3.0)
        self.assertIsNone(feed.to_event("KTPA", "x", 27.9, -82.5, obs["properties"], datetime(2026, 12, 16, tzinfo=timezone.utc)))

    def test_fetch_filters_by_radius_and_caches(self):
        obs = json.loads((FIX / "obs.json").read_text())
        stations = {"features": [
            {"properties": {"stationIdentifier": "KNEAR", "name": "Near"}, "geometry": {"coordinates": [-82.5, 27.95]}},
            {"properties": {"stationIdentifier": "KFAR", "name": "Far"}, "geometry": {"coordinates": [-100.0, 40.0]}}]}
        obs["properties"]["timestamp"] = datetime.now(timezone.utc).isoformat()
        http = Router({"/points/": {"properties": {"observationStations": "https://api.weather.gov/gridpoints/TBW/1,1/stations"}},
                       "/gridpoints/": stations, "/observations/latest": obs})
        feed = REGISTRY["nws_obs"](http)
        evs = feed.fetch([TAMPA])
        self.assertEqual([e.uid for e in evs], ["exerciser-obs-KNEAR"])
        feed.fetch([TAMPA])
        self.assertEqual(sum("/points/" in c[0] for c in http.calls), 1)   # station list cached

    def test_outside_coverage_is_not_fatal(self):
        feed = REGISTRY["nws_obs"](Router({"/points/": RuntimeError("404")}))
        self.assertEqual(feed.fetch([TAMPA]), [])


if __name__ == "__main__":
    unittest.main()

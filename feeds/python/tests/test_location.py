import unittest

from tak_feeds.config import ConfigError, parse_config
from tak_feeds.exerciser import Exerciser
from tak_feeds.gpsd import Fix
from tak_feeds.http import Http
from tak_feeds.transport import StdoutSink

BASE = {"server": {"protocol": "tcp"}}


def cfg(extra=None, **kw):
    return parse_config({**BASE, **(extra or {})}, environ=kw.pop("environ", {}), **kw)


class FakeGps:
    def __init__(self, fix=None):
        self.fix = fix


def fix(lat=10.0, lon=20.0):
    return Fix(lat=lat, lon=lon)


def exercise(c, gps=None):
    return Exerciser(c, StdoutSink(), Http(), once=True, gps=gps)


class ConfigTests(unittest.TestCase):
    def test_location_alone_is_enough(self):
        c = cfg({"location": {"lat": 27.95, "lon": -82.46}})
        self.assertEqual((c.location.lat, c.location.lon, c.location.radius_km), (27.95, -82.46, 150.0))

    def test_no_position_at_all_is_an_error(self):
        with self.assertRaisesRegex(ConfigError, "no position"):
            cfg()

    def test_lat_without_lon_is_an_error(self):
        with self.assertRaisesRegex(ConfigError, "both lat and lon"):
            cfg({"location": {"lat": 1.0}, "gpsd": {"enabled": True}})

    def test_range_checks(self):
        for bad in ({"lat": 91, "lon": 0}, {"lat": 0, "lon": 181}, {"lat": 0, "lon": 0, "radius_km": 0}, {"lat": "x", "lon": 0}):
            with self.assertRaises(ConfigError, msg=bad):
                cfg({"location": bad})

    def test_env_overrides_file_and_cli_overrides_env(self):
        base = {"location": {"lat": 1, "lon": 2, "radius_km": 10}}
        c = cfg(base, environ={"TAK_LAT": "27.9", "TAK_LON": "-82.4"})
        self.assertEqual((c.location.lat, c.location.lon, c.location.radius_km), (27.9, -82.4, 10.0))
        c = cfg(base, environ={"TAK_LAT": "27.9", "TAK_LON": "-82.4"}, location={"lat": 30.0, "lon": None, "radius_km": 5.0})
        self.assertEqual((c.location.lat, c.location.lon, c.location.radius_km), (30.0, -82.4, 5.0))

    def test_env_alone_supplies_a_position_and_blank_env_is_ignored(self):
        c = cfg(environ={"TAK_LAT": "27.9", "TAK_LON": "-82.4", "TAK_RADIUS_KM": ""})
        self.assertEqual(c.location.radius_km, 150.0)
        with self.assertRaises(ConfigError):
            cfg(environ={"TAK_LAT": "  ", "TAK_LON": ""})


class PositionTests(unittest.TestCase):
    LOC = {"location": {"lat": 27.95, "lon": -82.46, "radius_km": 80, "name": "Office"}, "gpsd": {"enabled": True}}

    def test_fixed_location_used_when_gps_has_no_fix(self):
        ex = exercise(cfg(self.LOC), FakeGps(None))
        areas = ex.current_areas()
        self.assertEqual([(a.name, a.lat, a.radius_km) for a in areas], [("Office", 27.95, 80.0)])

    def test_gps_wins_and_fixed_location_is_standby(self):
        ex = exercise(cfg(self.LOC), FakeGps(fix(10, 20)))
        self.assertEqual([(a.name, a.lat) for a in ex.current_areas()], [("gpsd", 10.0)])

    def test_switches_back_and_forth_as_the_fix_comes_and_goes(self):
        gps = FakeGps(None)
        ex = exercise(cfg(self.LOC), gps)
        with self.assertLogs("tak_feeds.exerciser", "INFO") as logs:
            ex.current_areas()
            gps.fix = fix()
            ex.current_areas()
            ex.current_areas()          # no change, no new log line
            gps.fix = None
            ex.current_areas()
        self.assertEqual([m.split(": ")[-1] for m in logs.output], ["fixed location", "gpsd", "fixed location"])

    def test_no_gps_at_all_uses_location(self):
        ex = exercise(cfg({"location": {"lat": 1.5, "lon": 2.5}}), None)
        self.assertEqual([(a.lat, a.lon) for a in ex.current_areas()], [(1.5, 2.5)])


if __name__ == "__main__":
    unittest.main()

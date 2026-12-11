import json
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from urllib.parse import parse_qs, urlparse

from tak_traffic_sim import adsb, tomtom

NOW = datetime(2026, 1, 1, tzinfo=timezone.utc)

READSB = {"now": 1, "aircraft": [
    {"hex": "a1b2c3", "flight": "DAL123  ", "lat": 27.98, "lon": -82.53, "alt_baro": 3500,
     "alt_geom": 3600, "gs": 210.0, "track": 270.0, "category": "A3", "squawk": "1200",
     "seen_pos": 0.4},
    {"hex": "~2d0001", "lat": 27.9, "lon": -82.4, "alt_baro": "ground", "category": "C1",
     "seen_pos": 2},
    {"hex": "abcdef", "flight": "N123", "category": "A7", "lat": 28.5, "lon": -81.3,
     "alt_baro": 900, "squawk": "7700", "seen_pos": 1},
    {"hex": "nopos00", "flight": "X"},
    {"hex": "old000", "lat": 27.95, "lon": -82.45, "seen_pos": 300},
]}


def test_parse_both_formats():
    assert len(adsb.parse_aircraft(json.dumps(READSB))) == 5
    assert adsb.parse_aircraft({"ac": [{"hex": "x"}], "total": 1}) == [{"hex": "x"}]


def test_aircraft_to_cot():
    ev = ET.fromstring(adsb.aircraft_to_cot(READSB["aircraft"][0], now=NOW, source="local"))
    assert ev.get("uid") == "ICAO-a1b2c3" and ev.get("type") == "a-n-A-C-F"
    assert ev.find("detail/contact").get("callsign") == "DAL123"
    assert float(ev.find("point").get("hae")) == round(3600 * 0.3048, 1)
    assert float(ev.find("detail/track").get("speed")) == round(210 * 0.514444, 1)
    assert "(local)" in ev.find("detail/remarks").text

    ground = ET.fromstring(adsb.aircraft_to_cot(READSB["aircraft"][1], now=NOW))
    assert ground.get("uid") == "ICAO-2d0001" and ground.get("type") == "a-n-G-E-V"

    helo = ET.fromstring(adsb.aircraft_to_cot(READSB["aircraft"][2], now=NOW))
    assert helo.get("type") == "a-n-A-C-H"
    assert helo.find("detail/remarks").text.startswith("SQUAWK 7700 EMERGENCY")

    assert adsb.aircraft_to_cot(READSB["aircraft"][3]) is None


def test_select_aircraft():
    keep = adsb.select_aircraft(READSB["aircraft"], center=(27.95, -82.46), radius_m=30000)
    assert [a["hex"] for a in keep] == ["a1b2c3", "~2d0001"]


def test_adsb_lol_url():
    assert adsb.adsb_lol_url(27.95, -82.46, 20000).endswith("/27.9500/-82.4600/11")
    assert adsb.adsb_lol_url(27.95, -82.46, 10_000_000).endswith("/250")


JAM = {
    "type": "Feature",
    "geometry": {"type": "LineString",
                 "coordinates": [[-82.46, 27.95], [-82.461, 27.951], [-82.462, 27.952]]},
    "properties": {"id": "abc123", "iconCategory": 6, "magnitudeOfDelay": 3,
                   "events": [{"description": "Stationary traffic", "code": 101}],
                   "from": "Exit 45", "to": "Exit 46", "length": 1609.34, "delay": 600,
                   "roadNumbers": ["I-275"]},
}
CRASH = {
    "type": "Feature",
    "geometry": {"type": "Point", "coordinates": [-82.5, 27.9]},
    "properties": {"id": "crash1", "iconCategory": 1, "magnitudeOfDelay": 2,
                   "events": [{"description": "Accident"}]},
}


def test_incidents_url_and_redact():
    url = tomtom.incidents_url("SECRET", 27.95, -82.46, 200_000)
    q = parse_qs(urlparse(url).query)
    min_lon, min_lat, max_lon, max_lat = map(float, q["bbox"][0].split(","))
    assert round(max_lat - min_lat, 2) == round(2 * 50_000 / 111_320, 2)  # clamped to 50 km
    assert q["key"] == ["SECRET"] and q["timeValidityFilter"] == ["present"]
    assert "SECRET" not in tomtom.redact(url)


def test_jam_marker_and_line():
    out = tomtom.incident_to_cot(JAM, now=NOW)
    uid = tomtom.incident_uid(JAM)
    assert set(out) == {uid, uid + "-line"}
    marker = ET.fromstring(out[uid])
    assert marker.get("type") == "b-m-p-s-m"
    assert marker.find("detail/contact").get("callsign") == "Jam: I-275"
    assert marker.find("detail/color").get("argb") == str(tomtom.signed_argb(tomtom.RED))
    remarks = marker.find("detail/remarks").text
    assert "Stationary traffic" in remarks and "delay 10 min" in remarks and "1.0 mi" in remarks
    line = ET.fromstring(out[uid + "-line"])
    assert line.get("type") == "u-d-f"
    assert [l.get("point") for l in line.findall("detail/link")] == [
        "27.950000,-82.460000", "27.951000,-82.461000", "27.952000,-82.462000"]


def test_crash_is_marker_only():
    out = tomtom.incident_to_cot(CRASH, now=NOW)
    assert len(out) == 1
    ev = ET.fromstring(next(iter(out.values())))
    assert ev.find("detail/contact").get("callsign") == "Accident"


def test_delete():
    ev = ET.fromstring(tomtom.delete_cot("TOMTOM-x-line", tomtom.LINE_TYPE, now=NOW))
    assert ev.get("type") == "t-x-d-d"
    link = ev.find("detail/link")
    assert (link.get("uid"), link.get("type")) == ("TOMTOM-x-line", "u-d-f")
    assert ev.find("detail/__forcedelete") is not None


def test_signed_argb():
    assert tomtom.signed_argb(0xFFFF0000) == -65536
    assert tomtom.signed_argb(0x7F000000) == 0x7F000000

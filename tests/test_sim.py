import xml.etree.ElementTree as ET
from datetime import datetime, timezone

import pytest

from tak_traffic_sim.sim import PROFILES, build_fleet, cot_time, distance_m, parse_mix

CENTER = (27.8428, -82.6995)


def test_parse_mix():
    mix = parse_mix("car:8, truck:2,helo")
    assert [(p.name, n) for p, n in mix] == [("car", 8), ("truck", 2), ("helo", 1)]


@pytest.mark.parametrize("bad", ["", "boat:3", "car:0", "car:-1", "car:x"])
def test_parse_mix_rejects(bad):
    with pytest.raises(ValueError):
        parse_mix(bad)


def test_fleet_uids_unique_and_stable():
    fleet = build_fleet(parse_mix("car:5,ems:2"), *CENTER, 2000, "TEST", seed=1)
    uids = [v.uid for v in fleet]
    assert len(set(uids)) == 7
    assert uids[0] == "TEST-CAR-001" and uids[-1] == "TEST-EMS-002"
    again = build_fleet(parse_mix("car:5,ems:2"), *CENTER, 2000, "TEST", seed=1)
    assert [(v.lat, v.lon) for v in fleet] == [(v.lat, v.lon) for v in again]


def test_vehicles_stay_near_center():
    radius = 1000
    fleet = build_fleet(parse_mix("car:5,helo:2"), *CENTER, radius, seed=42)
    for _ in range(3600):  # one simulated hour at 1 s steps
        for v in fleet:
            v.move(1.0)
            p = v.profile
            assert p.min_speed <= v.speed <= p.max_speed
            # Allow overshoot of a few seconds of travel before turning home.
            assert distance_m(v.lat, v.lon, *CENTER) < radius + 10 * p.max_speed


def test_vehicles_actually_move():
    (v,) = build_fleet(parse_mix("car:1"), *CENTER, 1000, seed=3)
    start = (v.lat, v.lon)
    v.move(2.0)
    moved = distance_m(*start, v.lat, v.lon)
    assert v.profile.min_speed * 2 * 0.9 <= moved <= v.profile.max_speed * 2 * 1.1


def test_cot_time_format():
    now = datetime(2026, 1, 2, 3, 4, 5, 678900, tzinfo=timezone.utc)
    assert cot_time(now=now) == "2026-01-02T03:04:05.678Z"
    assert cot_time(60, now=now) == "2026-01-02T03:05:05.678Z"


def test_to_cot_is_valid_event():
    (v,) = build_fleet(parse_mix("helo:1"), *CENTER, 1000, seed=7)
    now = datetime(2026, 1, 1, tzinfo=timezone.utc)
    ev = ET.fromstring(v.to_cot(stale_seconds=30, now=now))
    assert ev.tag == "event"
    assert ev.get("uid") == v.uid
    assert ev.get("type") == PROFILES["helo"].cot_type
    assert ev.get("how") == "m-g"
    assert ev.get("time") == ev.get("start") == "2026-01-01T00:00:00.000Z"
    assert ev.get("stale") == "2026-01-01T00:00:30.000Z"
    pt = ev.find("point")
    assert float(pt.get("lat")) == pytest.approx(v.lat, abs=1e-6)
    assert float(pt.get("hae")) == 300.0
    assert ev.find("detail/contact").get("callsign") == "HELO-01"
    assert float(ev.find("detail/track").get("speed")) == pytest.approx(v.speed, abs=0.05)

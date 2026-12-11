import json

import pytest

from tak_traffic_sim import roads
from tak_traffic_sim.roads import RoadNetwork, RoadVehicle, build_road_fleet, parse_maxspeed
from tak_traffic_sim.sim import METERS_PER_DEG_LAT, distance_m, parse_mix

LAT0, LON0 = 27.95, -82.46
N = 11  # grid of N x N intersections
STEP = 200.0  # meters between intersections
ONEWAY_ROW = 5  # this east-west street is one-way eastbound


def grid_overpass():
    """A synthetic Overpass response: a street grid centered on LAT0, LON0."""
    import math

    dlat = STEP / METERS_PER_DEG_LAT
    dlon = STEP / (METERS_PER_DEG_LAT * math.cos(math.radians(LAT0)))
    half = N // 2
    elements, nid = [], lambda r, c: r * N + c + 1
    for r in range(N):
        for c in range(N):
            elements.append({"type": "node", "id": nid(r, c),
                             "lat": LAT0 + (r - half) * dlat, "lon": LON0 + (c - half) * dlon})
    wid = 1000
    for r in range(N):
        tags = {"highway": "primary" if r == 0 else "residential"}
        if r == ONEWAY_ROW:
            tags["oneway"] = "yes"
        elements.append({"type": "way", "id": wid, "tags": tags,
                         "nodes": [nid(r, c) for c in range(N)]})
        wid += 1
    for c in range(N):
        elements.append({"type": "way", "id": wid, "tags": {"highway": "secondary", "maxspeed": "35 mph"},
                         "nodes": [nid(r, c) for r in range(N)]})
        wid += 1
    elements.append({"type": "way", "id": 1, "tags": {"highway": "footway"}, "nodes": [1, 2]})
    return {"elements": elements}


@pytest.fixture
def network():
    return RoadNetwork.from_overpass(grid_overpass())


def test_parse_maxspeed():
    assert parse_maxspeed("50") == pytest.approx(13.89, abs=0.01)
    assert parse_maxspeed("45 mph") == pytest.approx(20.12, abs=0.01)
    assert parse_maxspeed("signals") is None
    assert parse_maxspeed(None) is None


def test_network_shape(network):
    assert len(network.nodes) == N * N
    two_way_segments = 2 * (N - 1) * N * 2 - (N - 1)  # one row is one-way
    assert network.edge_count == two_way_segments
    # One-way row only has eastbound edges.
    row_nodes = {ONEWAY_ROW * N + c + 1 for c in range(N)}
    for a in row_nodes:
        for e in network.out[a]:
            if e.b in row_nodes:
                assert e.b == a + 1
    # maxspeed tag is honored.
    assert {round(e.speed, 1) for e in network.out[1]} == {15.6, 20.0}  # 35 mph secondary, primary default


def on_some_edge(v, net, tol=1.0):
    for edges in net.out.values():
        for e in edges:
            (la1, lo1), (la2, lo2) = net.nodes[e.a], net.nodes[e.b]
            d = distance_m(la1, lo1, v.lat, v.lon) + distance_m(v.lat, v.lon, la2, lo2)
            if d - e.length < tol:
                return True
    return False


def test_vehicles_stay_on_roads_and_in_area(network):
    radius = 900.0
    fleet = build_road_fleet(parse_mix("car:6,truck:2,helo:1"), LAT0, LON0, radius, network, seed=5)
    ground = [v for v in fleet if isinstance(v, RoadVehicle)]
    assert len(ground) == 8 and not isinstance(fleet[-1], RoadVehicle)
    start = [(v.lat, v.lon) for v in ground]
    for step in range(600):
        for v in fleet:
            v.move(1.0)
        if step % 50 == 0:
            for v in ground:
                assert on_some_edge(v, network)
                assert distance_m(v.lat, v.lon, LAT0, LON0) < radius + 2 * STEP
                assert v.speed <= v.profile.max_speed + 0.5
    assert all((v.lat, v.lon) != s for v, s in zip(ground, start))


def test_never_drives_wrong_way_on_oneway(network):
    row = {ONEWAY_ROW * N + c + 1 for c in range(N)}
    fleet = build_road_fleet(parse_mix("car:20"), LAT0, LON0, 1100, network, seed=9)
    for _ in range(1000):
        for v in fleet:
            v.move(1.0)
            if v.edge.a in row and v.edge.b in row:
                assert v.edge.b == v.edge.a + 1


def test_fetch_osm_uses_cache(tmp_path, monkeypatch):
    calls = []

    class FakeResp:
        def __init__(self, body):
            self.body = body

        def read(self):
            return self.body

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    def fake_urlopen(req, timeout):
        calls.append(req.data.decode())
        return FakeResp(json.dumps(grid_overpass()).encode())

    monkeypatch.setattr(roads.urllib.request, "urlopen", fake_urlopen)
    a = roads.fetch_osm(LAT0, LON0, 2000, cache_dir=tmp_path)
    b = roads.fetch_osm(LAT0, LON0, 2000, cache_dir=tmp_path)
    assert a == b and len(calls) == 1
    assert "residential" in calls[0]
    # Large areas skip small streets.
    roads.fetch_osm(LAT0, LON0, 20000, cache_dir=tmp_path)
    assert "residential" not in calls[1]


def test_no_roads_in_radius_raises(network):
    with pytest.raises(ValueError):
        build_road_fleet(parse_mix("car:1"), 0.0, 0.0, 500, network)

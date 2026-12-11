"""Drive simulated vehicles along real streets from OpenStreetMap.

The street network around the simulation center is downloaded once from the
public Overpass API (free, no key) and cached on disk, so later runs at the
same place work offline.
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import random
import re
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path

from .sim import Profile, Vehicle, bearing_deg, distance_m

log = logging.getLogger("tak_traffic_sim")

OVERPASS_URL = "https://overpass-api.de/api/interpreter"
USER_AGENT = "tak-traffic-sim (+https://github.com/tranzmatt/tak-server-exerciser)"

# Typical free-flow speed by OSM highway type, m/s (used without a maxspeed tag).
ROAD_SPEEDS = {
    "motorway": 29.0,  # ~65 mph
    "trunk": 24.0,
    "primary": 20.0,
    "secondary": 17.0,
    "tertiary": 14.0,
    "unclassified": 12.0,
    "residential": 11.0,
    "living_street": 5.0,
    "motorway_link": 18.0,
    "trunk_link": 16.0,
    "primary_link": 15.0,
    "secondary_link": 14.0,
    "tertiary_link": 12.0,
}
MAJOR_ROADS = {k for k in ROAD_SPEEDS if k not in ("residential", "living_street", "unclassified")}
# Above this radius, leave out small streets to keep the download reasonable.
MINOR_ROAD_RADIUS_LIMIT = 8000.0


def overpass_query(lat: float, lon: float, radius_m: float) -> str:
    kinds = sorted(MAJOR_ROADS if radius_m > MINOR_ROAD_RADIUS_LIMIT else ROAD_SPEEDS)
    pattern = "^(" + "|".join(kinds) + ")$"
    return (
        f'[out:json][timeout:90];'
        f'way(around:{radius_m:.0f},{lat:.6f},{lon:.6f})["highway"~"{pattern}"];'
        f'(._;>;);out body;'
    )


def default_cache_dir() -> Path:
    base = os.environ.get("XDG_CACHE_HOME") or os.path.join(os.path.expanduser("~"), ".cache")
    return Path(base) / "tak-traffic-sim"


def fetch_osm(lat: float, lon: float, radius_m: float, cache_dir: Path | None = None,
              url: str = OVERPASS_URL, timeout: float = 120.0) -> dict:
    """Return Overpass JSON for the roads around a point, using a disk cache."""
    query = overpass_query(lat, lon, radius_m)
    cache_dir = cache_dir or default_cache_dir()
    key = hashlib.sha256(query.encode()).hexdigest()[:16]
    path = cache_dir / f"roads-{lat:.3f}_{lon:.3f}_{radius_m:.0f}m-{key}.json"
    if path.exists():
        log.info("Using cached road network %s", path)
        return json.loads(path.read_text())

    log.info("Downloading roads within %.0f m from OpenStreetMap (Overpass)...", radius_m)
    req = urllib.request.Request(
        url,
        data=urllib.parse.urlencode({"data": query}).encode(),
        headers={"User-Agent": USER_AGENT},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read()
    data = json.loads(raw)
    cache_dir.mkdir(parents=True, exist_ok=True)
    path.write_bytes(raw)
    log.info("Cached road network at %s", path)
    return data


def parse_maxspeed(tag: str | None) -> float | None:
    """Convert an OSM maxspeed tag ("50", "45 mph") to m/s."""
    if not tag:
        return None
    m = re.match(r"\s*(\d+(?:\.\d+)?)\s*(mph|km/h|kmh|kph)?", tag)
    if not m:
        return None
    value = float(m.group(1))
    return value * (0.44704 if m.group(2) == "mph" else 1 / 3.6)


@dataclass
class Edge:
    a: int
    b: int
    length: float
    speed: float  # free-flow speed, m/s
    course: float


@dataclass
class RoadNetwork:
    nodes: dict[int, tuple[float, float]] = field(default_factory=dict)
    out: dict[int, list[Edge]] = field(default_factory=dict)

    @classmethod
    def from_overpass(cls, data: dict) -> "RoadNetwork":
        net = cls()
        coords = {
            el["id"]: (el["lat"], el["lon"])
            for el in data.get("elements", [])
            if el.get("type") == "node"
        }
        for el in data.get("elements", []):
            if el.get("type") != "way":
                continue
            tags = el.get("tags", {})
            hw = tags.get("highway")
            if hw not in ROAD_SPEEDS:
                continue
            speed = parse_maxspeed(tags.get("maxspeed")) or ROAD_SPEEDS[hw]
            oneway = tags.get("oneway", "")
            forward = True
            backward = not (
                oneway in ("yes", "true", "1")
                or hw == "motorway"
                or tags.get("junction") in ("roundabout", "circular")
            )
            if oneway == "-1":
                forward, backward = False, True
            if oneway == "no":
                backward = True
            refs = [n for n in el.get("nodes", []) if n in coords]
            for a, b in zip(refs, refs[1:]):
                if forward:
                    net._add(a, b, speed, coords)
                if backward:
                    net._add(b, a, speed, coords)
        return net

    def _add(self, a: int, b: int, speed: float, coords: dict) -> None:
        (lat1, lon1), (lat2, lon2) = coords[a], coords[b]
        length = distance_m(lat1, lon1, lat2, lon2)
        if length <= 0:
            return
        self.nodes[a] = coords[a]
        self.nodes[b] = coords[b]
        self.out.setdefault(a, []).append(
            Edge(a, b, length, speed, bearing_deg(lat1, lon1, lat2, lon2))
        )
        self.out.setdefault(b, [])

    @property
    def edge_count(self) -> int:
        return sum(len(v) for v in self.out.values())

    def edges_within(self, lat: float, lon: float, radius_m: float) -> list[Edge]:
        return [
            e
            for edges in self.out.values()
            for e in edges
            if distance_m(*self.nodes[e.a], lat, lon) <= radius_m
            and distance_m(*self.nodes[e.b], lat, lon) <= radius_m
        ]


def _turn_weight(delta_deg: float) -> float:
    turn = abs((delta_deg + 180) % 360 - 180)
    return 4.0 if turn < 30 else 2.0 if turn < 100 else 1.0


class RoadVehicle(Vehicle):
    """A ground vehicle that follows the road network, turning at intersections."""

    def __init__(self, *args, network: RoadNetwork, spawn_edges: list[Edge], **kwargs) -> None:
        super().__init__(*args, **kwargs)
        self.network = network
        self.spawn_edges = spawn_edges
        # Each driver goes a bit faster or slower than the road's free-flow speed.
        self.temperament = self.rng.uniform(0.85, 1.1)
        self._place(self.rng.choice(spawn_edges), self.rng.random())

    def _place(self, edge: Edge, fraction: float = 0.0) -> None:
        self.edge = edge
        self.along = edge.length * fraction
        self.speed = self._target_speed()
        self._update_position()

    def _target_speed(self) -> float:
        p = self.profile
        return max(p.min_speed * 0.5, min(p.max_speed, self.edge.speed * self.temperament))

    def _update_position(self) -> None:
        (lat1, lon1), (lat2, lon2) = self.network.nodes[self.edge.a], self.network.nodes[self.edge.b]
        f = self.along / self.edge.length
        self.lat = lat1 + (lat2 - lat1) * f
        self.lon = lon1 + (lon2 - lon1) * f
        self.course = self.edge.course

    def _next_edge(self) -> Edge:
        node = self.edge.b
        options = self.network.out.get(node, [])
        forward = [e for e in options if e.b != self.edge.a]
        inside = [
            e for e in forward
            if distance_m(*self.network.nodes[e.b], self.center_lat, self.center_lon)
            <= self.radius_m
        ]
        for choices in (inside, forward, options):
            if choices:
                # Prefer going roughly straight; sharp turns are less likely.
                weights = [_turn_weight(e.course - self.edge.course) for e in choices]
                return self.rng.choices(choices, weights)[0]
        # Dead end on a one-way street: reappear somewhere else.
        return self.rng.choice(self.spawn_edges)

    def move(self, dt: float) -> None:
        target = self._target_speed()
        self.speed += max(-3.0 * dt, min(2.0 * dt, target - self.speed))
        self.speed += self.rng.uniform(-1, 1) * 0.3 * dt
        self.speed = max(0.0, self.speed)
        remaining = self.speed * dt
        while self.along + remaining >= self.edge.length:
            remaining -= self.edge.length - self.along
            nxt = self._next_edge()
            if nxt.a != self.edge.b:  # respawned
                self._place(nxt)
                return
            self.edge, self.along = nxt, 0.0
        self.along += remaining
        self._update_position()


def build_road_fleet(
    mix: list[tuple[Profile, int]],
    center_lat: float,
    center_lon: float,
    radius_m: float,
    network: RoadNetwork,
    uid_prefix: str = "TRAFFIC-SIM",
    seed: int | None = None,
) -> list[Vehicle]:
    """Like ``sim.build_fleet``, but ground units drive on ``network``."""
    rng = random.Random(seed)
    spawn = network.edges_within(center_lat, center_lon, radius_m * 0.9)
    if not spawn:
        raise ValueError("no roads found inside the operating radius")
    fleet: list[Vehicle] = []
    for profile, count in mix:
        for i in range(1, count + 1):
            kwargs = dict(
                uid=f"{uid_prefix}-{profile.name.upper()}-{i:03d}",
                callsign=f"{profile.callsign_prefix}-{i:02d}",
                profile=profile,
                center_lat=center_lat,
                center_lon=center_lon,
                radius_m=radius_m,
                rng=rng,
            )
            if profile.ground:
                fleet.append(RoadVehicle(**kwargs, network=network, spawn_edges=spawn))
            else:
                fleet.append(Vehicle(**kwargs))
    return fleet

"""Vehicle movement model and Cursor on Target (CoT) generation.

This module has no network code, so it can be unit-tested on its own.
"""

from __future__ import annotations

import math
import random
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone

METERS_PER_DEG_LAT = 111_320.0


@dataclass(frozen=True)
class Profile:
    """How one kind of simulated unit looks and moves."""

    name: str
    cot_type: str
    callsign_prefix: str
    min_speed: float  # m/s
    max_speed: float  # m/s
    max_turn: float  # degrees of random course change per second
    max_accel: float  # m/s of random speed change per second
    hae: float  # height above ellipsoid, meters
    ground: bool = True  # drives on roads when a road network is loaded


PROFILES: dict[str, Profile] = {
    # Civilian ground vehicle, neutral affiliation.
    "car": Profile("car", "a-n-G-E-V-C", "CAR", 5.0, 32.0, 7.5, 1.0, 10.0),
    # Slower, steadier heavy vehicle.
    "truck": Profile("truck", "a-n-G-E-V-C", "TRUCK", 4.0, 25.0, 4.0, 0.5, 10.0),
    # Friendly emergency vehicle: fast and twitchy.
    "ems": Profile("ems", "a-f-G-E-V-C", "EMS", 10.0, 40.0, 10.0, 2.0, 10.0),
    # Civilian rotary-wing aircraft.
    "helo": Profile("helo", "a-n-A-C-H", "HELO", 30.0, 65.0, 3.0, 1.5, 300.0, ground=False),
}


def parse_mix(spec: str) -> list[tuple[Profile, int]]:
    """Parse a mix spec such as ``"car:8,truck:2,helo:1"``.

    A bare name counts as one unit (``"car,helo"`` == ``"car:1,helo:1"``).
    """
    mix: list[tuple[Profile, int]] = []
    for part in spec.split(","):
        part = part.strip()
        if not part:
            continue
        name, _, count = part.partition(":")
        name = name.strip().lower()
        if name not in PROFILES:
            raise ValueError(
                f"unknown vehicle type {name!r}; choose from {', '.join(PROFILES)}"
            )
        n = int(count) if count.strip() else 1
        if n < 0:
            raise ValueError(f"negative count for {name!r}")
        mix.append((PROFILES[name], n))
    if not any(n for _, n in mix):
        raise ValueError("vehicle mix is empty")
    return mix


def cot_time(offset_seconds: float = 0.0, now: datetime | None = None) -> str:
    """Return a CoT timestamp (UTC, millisecond precision, ``Z`` suffix)."""
    now = now or datetime.now(timezone.utc)
    t = now + timedelta(seconds=offset_seconds)
    return t.strftime("%Y-%m-%dT%H:%M:%S.") + f"{t.microsecond // 1000:03d}Z"


def distance_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    """Approximate ground distance in meters (equirectangular; fine at city scale)."""
    x = (lon2 - lon1) * METERS_PER_DEG_LAT * math.cos(math.radians((lat1 + lat2) / 2))
    y = (lat2 - lat1) * METERS_PER_DEG_LAT
    return math.hypot(x, y)


def bearing_deg(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    """Approximate bearing in degrees from point 1 to point 2 (0 = north)."""
    x = (lon2 - lon1) * math.cos(math.radians((lat1 + lat2) / 2))
    y = lat2 - lat1
    return math.degrees(math.atan2(x, y)) % 360


class Vehicle:
    """One simulated unit with a stable UID, so clients move one icon around."""

    def __init__(
        self,
        uid: str,
        callsign: str,
        profile: Profile,
        center_lat: float,
        center_lon: float,
        radius_m: float,
        rng: random.Random,
    ) -> None:
        self.uid = uid
        self.callsign = callsign
        self.profile = profile
        self.center_lat = center_lat
        self.center_lon = center_lon
        self.radius_m = radius_m
        self.rng = rng

        # Spawn uniformly inside 80% of the operating circle.
        r = radius_m * 0.8 * math.sqrt(rng.random())
        theta = rng.uniform(0, 2 * math.pi)
        self.lat = center_lat + (r * math.cos(theta)) / METERS_PER_DEG_LAT
        self.lon = center_lon + (r * math.sin(theta)) / (
            METERS_PER_DEG_LAT * math.cos(math.radians(center_lat))
        )
        self.course = rng.uniform(0, 360)
        self.speed = rng.uniform(profile.min_speed, profile.max_speed)

    def move(self, dt: float) -> None:
        """Advance the vehicle by ``dt`` seconds."""
        p = self.profile
        self.course = (self.course + self.rng.uniform(-1, 1) * p.max_turn * dt) % 360
        self.speed += self.rng.uniform(-1, 1) * p.max_accel * dt
        self.speed = max(p.min_speed, min(p.max_speed, self.speed))

        # Outside the operating area: head back toward the center.
        if distance_m(self.lat, self.lon, self.center_lat, self.center_lon) > self.radius_m:
            home = bearing_deg(self.lat, self.lon, self.center_lat, self.center_lon)
            self.course = (home + self.rng.uniform(-30, 30)) % 360

        dist = self.speed * dt
        rad = math.radians(self.course)
        self.lat += (dist * math.cos(rad)) / METERS_PER_DEG_LAT
        self.lon += (dist * math.sin(rad)) / (
            METERS_PER_DEG_LAT * math.cos(math.radians(self.lat))
        )

    def to_cot(self, stale_seconds: float = 60.0, now: datetime | None = None) -> bytes:
        """Return this vehicle's current position as a CoT XML event."""
        now = now or datetime.now(timezone.utc)
        ts = cot_time(now=now)
        event = ET.Element(
            "event",
            {
                "version": "2.0",
                "uid": self.uid,
                "type": self.profile.cot_type,
                "how": "m-g",
                "time": ts,
                "start": ts,
                "stale": cot_time(stale_seconds, now=now),
            },
        )
        ET.SubElement(
            event,
            "point",
            {
                "lat": f"{self.lat:.6f}",
                "lon": f"{self.lon:.6f}",
                "hae": f"{self.profile.hae:.1f}",
                "ce": "10.0",
                "le": "10.0",
            },
        )
        detail = ET.SubElement(event, "detail")
        ET.SubElement(detail, "contact", {"callsign": self.callsign})
        ET.SubElement(
            detail,
            "track",
            {"course": f"{self.course:.1f}", "speed": f"{self.speed:.1f}"},
        )
        remarks = ET.SubElement(detail, "remarks")
        remarks.text = f"Simulated {self.profile.name} (tak-traffic-sim)"
        return ET.tostring(event)


def build_fleet(
    mix: list[tuple[Profile, int]],
    center_lat: float,
    center_lon: float,
    radius_m: float,
    uid_prefix: str = "TRAFFIC-SIM",
    seed: int | None = None,
) -> list[Vehicle]:
    """Create the vehicles described by ``mix``."""
    rng = random.Random(seed)
    fleet: list[Vehicle] = []
    for profile, count in mix:
        for i in range(1, count + 1):
            fleet.append(
                Vehicle(
                    uid=f"{uid_prefix}-{profile.name.upper()}-{i:03d}",
                    callsign=f"{profile.callsign_prefix}-{i:02d}",
                    profile=profile,
                    center_lat=center_lat,
                    center_lon=center_lon,
                    radius_m=radius_m,
                    rng=rng,
                )
            )
    return fleet

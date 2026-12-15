"""Cursor-on-Target event model and XML serialisation."""

from __future__ import annotations

import xml.etree.ElementTree as ET
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone

UNKNOWN = 9999999.0  # CoT convention for "unknown" hae / ce / le


def iso(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


@dataclass
class CotEvent:
    uid: str
    type: str
    lat: float
    lon: float
    hae: float = UNKNOWN
    ce: float = UNKNOWN
    le: float = UNKNOWN
    how: str = "m-g"
    callsign: str | None = None
    remarks: str | None = None
    course: float | None = None      # degrees true
    speed_ms: float | None = None    # metres per second
    stale_seconds: float = 300.0
    shape: list[list[float]] | None = None   # [[lon, lat], ...] closed-polygon vertices (type u-d-f)
    stroke_color: int | None = None          # signed ARGB int
    fill_color: int | None = None
    stroke_weight: float = 2.0
    color: int | None = None                 # signed ARGB colour for spot markers (and the default icon tint)
    icon: str | None = None                  # TAK iconsetpath; defaults to a coloured spot-map icon

    def __post_init__(self) -> None:
        if not -90.0 <= self.lat <= 90.0 or not -180.0 <= self.lon <= 180.0:
            raise ValueError(f"coordinates out of range: {self.lat}, {self.lon}")

    def to_xml(self, now: datetime | None = None) -> bytes:
        now = now or datetime.now(timezone.utc)
        ev = ET.Element(
            "event",
            version="2.0",
            uid=self.uid,
            type=self.type,
            how=self.how,
            time=iso(now),
            start=iso(now),
            stale=iso(now + timedelta(seconds=self.stale_seconds)),
        )
        ET.SubElement(
            ev,
            "point",
            lat=f"{self.lat:.6f}",
            lon=f"{self.lon:.6f}",
            hae=f"{self.hae:.1f}",
            ce=f"{self.ce:.1f}",
            le=f"{self.le:.1f}",
        )
        detail = ET.SubElement(ev, "detail")
        if self.callsign:
            ET.SubElement(detail, "contact", callsign=self.callsign)
        if self.course is not None or self.speed_ms is not None:
            ET.SubElement(
                detail,
                "track",
                course=f"{(self.course or 0.0) % 360:.1f}",
                speed=f"{max(self.speed_ms or 0.0, 0.0):.1f}",
            )
        if self.color is not None:
            ET.SubElement(detail, "color", argb=str(self.color))
            icon = self.icon or (f"COT_MAPPING_SPOTMAP/b-m-p-s-m/{self.color}" if self.type == "b-m-p-s-m" else None)
            if icon:
                ET.SubElement(detail, "usericon", iconsetpath=icon)
        elif self.icon:
            ET.SubElement(detail, "usericon", iconsetpath=self.icon)
        for lon, lat in self.shape or []:
            ET.SubElement(detail, "link", point=f"{lat:.6f},{lon:.6f}")
        if self.shape:
            ET.SubElement(detail, "strokeColor", value=str(self.stroke_color if self.stroke_color is not None else -1))
            ET.SubElement(detail, "strokeWeight", value=f"{self.stroke_weight:.1f}")
            if self.fill_color is not None:
                ET.SubElement(detail, "fillColor", value=str(self.fill_color))
            ET.SubElement(detail, "labels_on", value="false")
        if self.remarks:
            ET.SubElement(detail, "remarks").text = self.remarks
        # No XML declaration: TAK Server streaming expects bare <event/> elements.
        return ET.tostring(ev, encoding="unicode").encode("utf-8")

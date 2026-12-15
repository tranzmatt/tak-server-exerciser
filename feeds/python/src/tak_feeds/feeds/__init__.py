"""Feed registry. Add a new feed by writing a Feed subclass and listing it here."""

from __future__ import annotations

from .adsb import AdsbFeed
from .ais import AisFeed
from .base import Area, Feed, StreamContext, StreamFeed
from .eonet import EonetFeed
from .firms import FirmsFeed
from .nws import NwsFeed
from .nws_obs import NwsObsFeed
from .tomtom import TomTomTrafficFeed
from .usgs import UsgsFeed

REGISTRY: dict[str, type[Feed]] = {
    cls.name: cls for cls in (AdsbFeed, UsgsFeed, NwsFeed, NwsObsFeed, EonetFeed, TomTomTrafficFeed, FirmsFeed, AisFeed)
}

__all__ = ["Area", "Feed", "StreamContext", "StreamFeed", "REGISTRY"]

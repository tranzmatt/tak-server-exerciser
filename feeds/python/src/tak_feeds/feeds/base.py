"""Feed interface shared by all public-data sources."""

from __future__ import annotations

import abc
import os
import threading
from dataclasses import dataclass
from typing import Callable

from ..cot import CotEvent


@dataclass(frozen=True)
class Area:
    name: str
    lat: float
    lon: float
    radius_km: float


@dataclass
class StreamContext:
    """What a streaming feed needs from the exerciser."""
    areas: Callable[[], list]            # current areas (may follow GPS)
    emit: Callable[[list], None]         # send CotEvents
    stop: threading.Event


class Feed(abc.ABC):
    """A source of public data that turns into CoT events for a set of areas."""

    name: str = ""
    default_interval: float = 60.0   # seconds between polls
    default_stale: float = 300.0     # CoT stale time in seconds
    description: str = ""
    key_env: str | None = None       # environment variable holding an API key, if the feed needs one
    streaming: bool = False          # True for feeds that hold a connection open (see StreamFeed)

    def __init__(self, http, options: dict | None = None):
        options = options or {}
        self.http = http
        self.options = options
        self.interval = float(options.get("interval", self.default_interval))
        self.stale_seconds = float(options.get("stale_seconds", self.default_stale))
        self.max_entities = int(options.get("max_entities", 500))
        self.api_key = ""
        if self.key_env or options.get("api_key_env"):
            self.key_env = str(options.get("api_key_env", self.key_env))
            self.api_key = os.environ.get(self.key_env, "")
            if not self.api_key:
                raise ValueError(
                    f"the {self.name!r} feed needs an API key in the {self.key_env} environment variable "
                    f"(or set [feeds.{self.name}] enabled = false)")
            from ..http import register_secret
            register_secret(self.api_key)

    @abc.abstractmethod
    def fetch(self, areas: list[Area]) -> list[CotEvent]:
        """Poll the source once and return CoT events for all areas."""


class StreamFeed(Feed):
    """A feed that keeps a connection open and pushes events as they arrive."""

    streaming = True
    once_seconds: float = 20.0   # how long `run --once` listens

    def __init__(self, http, options: dict | None = None):
        super().__init__(http, options)
        self.once_seconds = float((options or {}).get("once_seconds", self.once_seconds))

    def fetch(self, areas: list[Area]) -> list:  # not used for streaming feeds
        return []

    @abc.abstractmethod
    def run(self, ctx: StreamContext) -> None:
        """Block until ctx.stop is set, reconnecting as needed and calling ctx.emit(events)."""

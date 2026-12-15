"""Orchestrates feeds, pacing and statistics."""

from __future__ import annotations

import logging
import threading
import time
from collections import Counter

from .config import Config
from .cot import CotEvent
from .feeds import REGISTRY, Area, Feed, StreamContext
from .preflight import Plan, make_plan
from .transport import Sink

log = logging.getLogger(__name__)


class PacedSink:
    """Thread-safe wrapper that limits the send rate (events per second)."""

    def __init__(self, sink: Sink, rate: float):
        self.sink = sink
        self.min_gap = 1.0 / rate if rate > 0 else 0.0
        self._lock = threading.Lock()
        self._next = 0.0

    def send(self, data: bytes) -> bool:
        if self.min_gap:
            with self._lock:
                now = time.monotonic()
                wait = self._next - now
                self._next = max(now, self._next) + self.min_gap
            if wait > 0:
                time.sleep(wait)
        return self.sink.send(data)

    def close(self) -> None:
        self.sink.close()


class Exerciser:
    def __init__(self, cfg: Config, sink: Sink, http, once: bool = False, gps=None, strict: bool = False):
        self.cfg = cfg
        self.sink = PacedSink(sink, cfg.run.send_rate)
        self.once = once
        self.gps = gps  # optional GpsdClient
        self._position_source: str | None = None  # last logged source: gpsd / fixed location / none
        self.stop_event = threading.Event()
        self.sent: Counter[str] = Counter()
        self.failed: Counter[str] = Counter()
        self.errors: Counter[str] = Counter()
        self.feeds = self._build_feeds(http, strict)

    def _build_feeds(self, http, strict: bool) -> list[Feed]:
        self.plan: Plan = make_plan(self.cfg, strict)
        for st in self.plan.statuses:
            if st.ready:
                log.info("feed %-8s ready   (%s)", st.name, st.detail)
            else:
                log.warning("feed %-8s skipped (%s)", st.name, st.detail)
        feeds = [REGISTRY[n](http, self.cfg.feeds.get(n, {})) for n in self.plan.enabled]
        if not feeds:
            raise ValueError("no feeds can run (see the skipped reasons above)")
        return feeds

    def current_areas(self) -> list[Area]:
        """Configured areas plus the current position: the gpsd fix if there is one, else the fixed [location]."""
        areas = list(self.cfg.areas)
        fix = self.gps.fix if self.gps else None
        loc = self.cfg.location
        if fix:
            areas.append(Area("gpsd", fix.lat, fix.lon, self.cfg.gpsd.radius_km))
            source = "gpsd"
        elif loc.lat is not None:
            areas.append(Area(loc.name, loc.lat, loc.lon, loc.radius_km))
            source = "fixed location"
        else:
            source = "none"
        if source != self._position_source:
            if self._position_source is not None or source != "none":
                log.info("position source: %s", source if source != "none" else "none (waiting for a gpsd fix)")
            self._position_source = source
        return areas

    # -- sending ---------------------------------------------------------------
    def _emit(self, source: str, events: list[CotEvent]) -> None:
        for ev in events:
            if self.stop_event.is_set():
                return
            if self.sink.send(ev.to_xml()):
                self.sent[source] += 1
            else:
                self.failed[source] += 1

    def _feed_loop(self, feed: Feed) -> None:
        while not self.stop_event.is_set():
            areas = self.current_areas()
            if not areas:  # waiting for the first gpsd fix
                log.info("%s: waiting for a gpsd fix", feed.name)
                if self.once or self.stop_event.wait(5):
                    return
                continue
            try:
                events = feed.fetch(areas)
                log.info("%s: %d events", feed.name, len(events))
                self._emit(feed.name, events)
            except Exception as exc:
                self.errors[feed.name] += 1
                log.warning("%s: poll failed: %s", feed.name, exc)
            if self.once:
                return
            self.stop_event.wait(feed.interval)

    def _stream_loop(self, feed) -> None:
        stop = self.stop_event
        if self.once:  # listen briefly, then finish
            stop = threading.Event()
            threading.Timer(feed.once_seconds, stop.set).start()
        ctx = StreamContext(areas=self.current_areas, emit=lambda evs: self._emit(feed.name, evs), stop=stop)
        while not stop.is_set() and not self.stop_event.is_set():
            try:
                feed.run(ctx)
            except Exception as exc:
                self.errors[feed.name] += 1
                log.warning("%s: stream failed: %s", feed.name, exc)
                stop.wait(10)

    def _pli_loop(self) -> None:
        ident = self.cfg.identity
        while not self.stop_event.is_set():
            fix = self.gps.fix if self.gps else None
            if fix:
                pos = dict(lat=fix.lat, lon=fix.lon, course=fix.track, speed_ms=fix.speed_ms)
                if fix.hae is not None:
                    pos["hae"] = fix.hae
            elif self.cfg.location.lat is not None:
                pos = dict(lat=self.cfg.location.lat, lon=self.cfg.location.lon)
            elif self.cfg.areas:
                pos = dict(lat=self.cfg.areas[0].lat, lon=self.cfg.areas[0].lon)
            else:
                pos = None  # no position yet
            if pos:
                self._emit("pli", [CotEvent(
                    uid=ident.uid, type="a-f-G-U-C", callsign=ident.callsign,
                    remarks="tak-server-exerciser", stale_seconds=ident.pli_interval * 3, **pos,
                )])
            if self.once:
                return
            self.stop_event.wait(ident.pli_interval if pos else 5.0)

    def _stats_loop(self) -> None:
        while not self.stop_event.wait(self.cfg.run.stats_interval):
            log.info("stats: %s", self.summary())

    def summary(self) -> str:
        keys = sorted(set(self.sent) | set(self.failed) | set(self.errors))
        return ", ".join(
            f"{k}: sent={self.sent[k]} failed={self.failed[k]} poll_errors={self.errors[k]}" for k in keys
        ) or "nothing sent yet"

    # -- lifecycle -------------------------------------------------------------
    def run(self, duration: float | None = None) -> None:
        threads = [
            threading.Thread(target=self._stream_loop if f.streaming else self._feed_loop, args=(f,),
                             name=f"feed-{f.name}", daemon=True)
            for f in self.feeds
        ]
        if self.cfg.identity.send_pli:
            threads.append(threading.Thread(target=self._pli_loop, name="pli", daemon=True))
        if not self.once:
            threads.append(threading.Thread(target=self._stats_loop, name="stats", daemon=True))
        for t in threads:
            t.start()
        try:
            if self.once:
                for t in threads:
                    t.join()
            else:
                self.stop_event.wait(duration)
        except KeyboardInterrupt:
            pass
        finally:
            self.stop_event.set()
            self.sink.close()
            log.info("final: %s", self.summary())

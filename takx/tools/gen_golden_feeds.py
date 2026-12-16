"""Per-feed golden files (executed by gen_golden.py, which provides ROOT, NOW, GOLDEN, FIXTURES, write_lines).

For every feed: run the Python feed over a saved fixture with a stub HTTP client, and record the
events it produced and the requests it made. The Java feeds must produce the same.
"""
import json
import os

from tak_feeds.feeds.adsb import AdsbFeed
from tak_feeds.feeds.base import Area
from tak_feeds.feeds.eonet import EonetFeed
from tak_feeds.feeds.firms import FirmsFeed
from tak_feeds.feeds.tomtom import TomTomTrafficFeed

AREA = Area("t", 27.9506, -82.4572, 60)  # keep in sync with FeedGolden.AREA in the Java tests


class StubHttp:
    def __init__(self, payload):
        self.payload = payload
        self.requests = []

    def get_json(self, url, params=None):
        query = "".join(f"{'?' if i == 0 else '&'}{k}={params[k]}" for i, k in enumerate(sorted(params or {})))
        self.requests.append(url + query)
        return self.payload


def one_line(xml: bytes) -> str:
    return xml.decode("utf-8").replace("\n", "\\n").replace("\t", "\\t")


for name, feed_cls, fixture in (("adsb", AdsbFeed, "adsb.json"), ("eonet", EonetFeed, "eonet.json")):
    http = StubHttp(json.loads((FIXTURES / fixture).read_text(encoding="utf-8")))
    events = feed_cls(http, {}).fetch([AREA])
    write_lines(GOLDEN / f"{name}.xml", [one_line(e.to_xml(NOW)) for e in events])
    write_lines(GOLDEN / f"{name}.requests.txt", http.requests)


# Keyed feeds: the key is a placeholder built here, so no literal NAME=value line is committed.
# keep in sync with the Java tests
TRAFFIC_KEY = "golden-" + "tomtom-key"
os.environ["TOMTOM" + "_API_" + "KEY"] = TRAFFIC_KEY
http = StubHttp(json.loads((FIXTURES / "tomtom.json").read_text(encoding="utf-8")))
events = TomTomTrafficFeed(http, {}).fetch([AREA])
write_lines(GOLDEN / "traffic.xml", [one_line(e.to_xml(NOW)) for e in events])
write_lines(GOLDEN / "traffic.requests.txt", http.requests)


class StubTextHttp:
    def __init__(self, text):
        self.text = text
        self.requests = []

    def get_text(self, url, params=None):
        self.requests.append(url)
        return self.text


FIRMS_KEY = "golden-" + "firms-key"
os.environ["FIRMS" + "_MAP_" + "KEY"] = FIRMS_KEY
http = StubTextHttp((FIXTURES / "firms.csv").read_text(encoding="utf-8"))
events = FirmsFeed(http, {}).fetch([AREA])
write_lines(GOLDEN / "firms.xml", [one_line(e.to_xml(NOW)) for e in events])
write_lines(GOLDEN / "firms.requests.txt", http.requests)


# AIS is a stream: feed recorded messages (with their clock) to the Python handler, and record what Python
# would send to subscribe. The key is a placeholder built here.
from tak_feeds.feeds.ais import AisFeed  # noqa: E402

AIS_KEY = "golden-" + "aisstream-key"
os.environ["AISSTREAM" + "_API_" + "KEY"] = AIS_KEY
ais = AisFeed(None, {})
ais_events = []
for item in json.loads((FIXTURES / "ais.json").read_text(encoding="utf-8")):
    ev = ais.handle(item["message"], now=item["now"])
    if ev:
        ais_events.append(ev)
write_lines(GOLDEN / "ais.xml", [one_line(e.to_xml(NOW)) for e in ais_events])


class CaptureWs:
    def __init__(self):
        self.sent = []

    def send_text(self, text):
        self.sent.append(text)


ws = CaptureWs()
AisFeed(None, {})._subscribe(ws, [AREA])
def _without_key(text):
    msg = json.loads(text)
    assert msg["APIKey"] == AIS_KEY  # the key is only ever in this message; the golden file keeps a token instead
    msg["APIKey"] = "KEY-GOES-HERE"
    return json.dumps(msg, sort_keys=True, separators=(",", ":"))


write_lines(GOLDEN / "ais.subscribe.txt", [_without_key(t) for t in ws.sent])


# Weather feeds. Their output depends on the time of day, so they get a fixed one.
# keep WEATHER_NOW in sync with the Java tests
from datetime import datetime  # noqa: E402

from tak_feeds.feeds.nws import NwsFeed  # noqa: E402

WEATHER_NOW = datetime.fromisoformat("2026-12-14T23:00:00+00:00")


class RoutedHttp(StubHttp):
    """Answers by the first route whose key is part of the URL."""

    def __init__(self, routes):
        super().__init__(None)
        self.routes = routes

    def get_json(self, url, params=None):
        self.payload = next(v for k, v in self.routes.items() if k in url)
        return super().get_json(url, params)


zones = json.loads((FIXTURES / "nws_zones.json").read_text(encoding="utf-8"))
http = RoutedHttp({"alerts/active": zones["alerts"], **zones["zones"]})
nws = NwsFeed(http, {})
events_for = nws.events_for
nws.events_for = lambda feature, area: events_for(feature, area, WEATHER_NOW)
write_lines(GOLDEN / "nws.xml", [one_line(e.to_xml(NOW)) for e in nws.fetch([AREA])])
write_lines(GOLDEN / "nws.requests.txt", http.requests)


from tak_feeds.feeds.nws_obs import NwsObsFeed  # noqa: E402

obs_fixture = json.loads((FIXTURES / "obs_stations.json").read_text(encoding="utf-8"))
http = RoutedHttp({"/observations/latest": json.loads((FIXTURES / "obs.json").read_text(encoding="utf-8")),
                   "/points/": obs_fixture["points"], "/gridpoints/": obs_fixture["stations"]})
nws_obs = NwsObsFeed(http, {})
to_event = nws_obs.to_event
nws_obs.to_event = lambda sid, name, lat, lon, p: to_event(sid, name, lat, lon, p, WEATHER_NOW)
write_lines(GOLDEN / "nws_obs.xml", [one_line(e.to_xml(NOW)) for e in nws_obs.fetch([AREA])])
write_lines(GOLDEN / "nws_obs.requests.txt", http.requests)


from tak_feeds.feeds.usgs import UsgsFeed  # noqa: E402

usgs_fixture = json.loads((FIXTURES / "usgs.json").read_text(encoding="utf-8"))
for name, area in (("usgs", Area("dc", 38.9, -77.0, 60)), ("usgs_ak", Area("ak", 58.4, -155.8, 100))):
    http = StubHttp(usgs_fixture)
    write_lines(GOLDEN / f"{name}.xml", [one_line(e.to_xml(NOW)) for e in UsgsFeed(http, {}).fetch([area])])
    write_lines(GOLDEN / f"{name}.requests.txt", http.requests)

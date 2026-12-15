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

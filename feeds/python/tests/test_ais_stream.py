"""The AIS connection loop, with a scripted socket in place of aisstream.io."""

import json
import os
import threading
import unittest
from unittest import mock

from tak_feeds.feeds import Area, ais
from tak_feeds.feeds.base import StreamContext


class Socket:
    def __init__(self, on_recv):
        self.sent = []
        self.on_recv = on_recv
        self.received = 0

    def connect(self):
        pass

    def send_text(self, text):
        self.sent.append(json.loads(text))

    def recv(self, timeout):
        self.received += 1
        return self.on_recv(self.received)

    def close(self):
        pass


class AisStreamTests(unittest.TestCase):
    def test_resubscribes_in_busy_water_where_messages_never_pause(self):
        now = [0.0]
        here = [Area("t", 27.9, -82.4, 60.0)]
        stop = threading.Event()

        def on_recv(n):
            now[0] += 1.0  # a message every second, never a quiet spell
            if n == 1:
                here[0] = Area("t", 28.1, -82.4, 60.0)  # about 22 km north
            elif n == 10:
                stop.set()
            return json.dumps({"MessageType": "Unknown"})

        socket = Socket(on_recv)
        with mock.patch.dict(os.environ, {"AISSTREAM_API_KEY": "placeholder"}), \
                mock.patch.object(ais, "WebSocketClient", lambda *a, **k: socket), \
                mock.patch.object(ais.time, "monotonic", lambda: now[0]):
            feed = ais.AisFeed(None)
            feed.run(StreamContext(areas=lambda: list(here), emit=lambda events: None, stop=stop))
        self.assertEqual(2, len(socket.sent), "subscribed again around the new place, once")


if __name__ == "__main__":
    unittest.main()

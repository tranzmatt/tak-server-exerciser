import json
import os
import socket
import struct
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

from tak_feeds.config import Config, IdentityConfig, KeysConfig, RunConfig, ServerConfig, parse_config
from tak_feeds.exerciser import Exerciser
from tak_feeds.feeds import REGISTRY, Area, StreamContext
from tak_feeds.http import redact, register_secret
from tak_feeds.keys import load_keys, parse_keys_file
from tak_feeds.preflight import make_plan
from tak_feeds.transport import StdoutSink
from tak_feeds.ws import WebSocketClient, WebSocketError

import base64
import hashlib

AREA = Area("a", 27.9, -82.6, 50)
GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


def write_keys(text):
    f = tempfile.NamedTemporaryFile("w", suffix=".keys", delete=False)
    f.write(text); f.close()
    return f.name


class KeysTests(unittest.TestCase):
    def test_parse_formats_and_filtering(self):
        path = write_keys("# comment\nexport A_KEY=abc123\nB_KEY='quoted value'\nC_KEY=\"dq\"  # trailing\n"
                          "D_KEY=plain # note\nIGNORED=zzz\nEMPTY=\n")
        got = parse_keys_file(path, {"A_KEY", "B_KEY", "C_KEY", "D_KEY", "EMPTY", "MISSING"})
        self.assertEqual(got, {"A_KEY": "abc123", "B_KEY": "quoted value", "C_KEY": "dq", "D_KEY": "plain"})

    def test_shell_expansion_is_not_executed_or_used(self):
        marker = Path(tempfile.mkdtemp()) / "pwned"
        path = write_keys(f"A_KEY=$(touch {marker})\nB_KEY=`touch {marker}`\nC_KEY=$HOME\nD_KEY=${{HOME}}\n")
        self.assertEqual(parse_keys_file(path, {"A_KEY", "B_KEY", "C_KEY", "D_KEY"}), {})
        self.assertFalse(marker.exists())

    def test_env_wins_and_sources_reported(self):
        path = write_keys("A_KEY=from-file\nB_KEY=from-file\n")
        env = {"A_KEY": "from-env"}
        src = load_keys({"A_KEY", "B_KEY", "C_KEY"}, path, env)
        self.assertEqual(src, {"A_KEY": "env", "B_KEY": "file", "C_KEY": None})
        self.assertEqual((env["A_KEY"], env["B_KEY"]), ("from-env", "from-file"))
        self.assertNotIn("C_KEY", env)

    def test_missing_file_is_not_fatal(self):
        self.assertEqual(load_keys({"A"}, "/nonexistent/keys", {}), {"A": None})


class PlanTests(unittest.TestCase):
    def cfg(self, feeds=None, keys=None):
        return Config(areas=[AREA], feeds=feeds or {}, keys=KeysConfig(file=keys))

    def test_default_run_enables_only_what_has_keys(self):
        env = {"TOMTOM_API_KEY": "k" * 10}
        plan = make_plan(self.cfg(), environ=env)
        names = {s.name: s for s in plan.statuses}
        self.assertTrue(names["traffic"].ready and names["adsb"].ready)
        self.assertFalse(names["ais"].ready or names["firms"].ready)
        self.assertIn("AISSTREAM_API_KEY not found", names["ais"].detail)
        self.assertNotIn("k" * 10, " ".join(s.detail for s in plan.statuses))

    def test_keys_file_enables_feed(self):
        path = write_keys("FIRMS_MAP_KEY=firmskey123\n")
        env = {}
        plan = make_plan(self.cfg({"firms": {}}, path), environ=env)
        self.assertTrue(plan.statuses[0].ready)
        self.assertIn("keys file", plan.statuses[0].detail)
        self.assertEqual(env["FIRMS_MAP_KEY"], "firmskey123")

    def test_strict_and_disabled_and_unknown(self):
        with self.assertRaises(ValueError):
            make_plan(self.cfg({"ais": {}}), strict=True, environ={})
        plan = make_plan(self.cfg({"adsb": {"enabled": False}, "ais": {"api_key_env": "MY_AIS"}}), environ={"MY_AIS": "abcdef"})
        self.assertEqual([(s.name, s.ready) for s in plan.statuses], [("adsb", False), ("ais", True)])
        with self.assertRaises(ValueError):
            make_plan(self.cfg({"nope": {}}), environ={})

    def test_config_keys_section(self):
        cfg = parse_config({"area": [{"lat": 1, "lon": 1}], "keys": {"file": "~/x.keys"}})
        self.assertEqual(cfg.keys.file, str(Path("~/x.keys").expanduser()))


FIRMS_CSV = ("latitude,longitude,bright_ti4,scan,track,acq_date,acq_time,satellite,instrument,confidence,version,bright_ti5,frp,daynight\n"
             "27.5,-82.5,340.1,0.4,0.4,2026-12-14,1830,N20,VIIRS,n,2.0NRT,290.0,12.5,D\n"
             "27.6,-82.4,330.0,0.4,0.4,2026-12-14,0715,N20,VIIRS,l,2.0NRT,290.0,2.0,N\n"
             "27.7,-82.3,360.0,0.4,0.4,2026-12-14,1830,N,VIIRS,h,2.0NRT,290.0,40.0,D\n")


class TextHttp:
    def __init__(self, text=FIRMS_CSV, exc=None):
        self.text, self.exc, self.urls = text, exc, []

    def get_text(self, url, params=None):
        self.urls.append(url)
        if self.exc:
            raise self.exc
        return self.text


class FirmsTests(unittest.TestCase):
    def feed(self, opts=None, http=None):
        with mock.patch.dict(os.environ, {"FIRMS_MAP_KEY": "firmssecret99"}):
            return REGISTRY["firms"](http or TextHttp(), opts)

    def test_events_ranked_and_low_confidence_dropped(self):
        evs = self.feed({"sources": ["VIIRS_NOAA20_NRT"]}).fetch([AREA])
        self.assertEqual([e.callsign for e in evs], ["Fire hotspot 40 MW", "Fire hotspot 12 MW"])
        self.assertIn("2026-12-14 18:30 UTC", evs[1].remarks)
        self.assertIn("340 K", evs[1].remarks)
        low = self.feed({"min_confidence": "low", "sources": ["X"]}).fetch([AREA])
        self.assertEqual(len(low), 3)

    def test_url_has_bbox_key_days(self):
        http = TextHttp()
        self.feed({"day_range": 9, "sources": ["VIIRS_SNPP_NRT"]}, http).fetch([AREA])
        self.assertRegex(http.urls[0], r"/api/area/csv/firmssecret99/VIIRS_SNPP_NRT/-?\d+\.\d+,-?\d+\.\d+,-?\d+\.\d+,-?\d+\.\d+/5$")

    def test_api_error_text_raises_without_leaking_key(self):
        f = self.feed(http=TextHttp("Invalid MAP_KEY."))
        with self.assertRaises(ValueError) as cm:
            f.fetch([AREA])
        self.assertIn("Invalid MAP_KEY", str(cm.exception))
        self.assertNotIn("firmssecret99", redact(f"GET https://x/api/area/csv/firmssecret99/S failed"))

    def test_modis_numeric_confidence(self):
        from tak_feeds.feeds.firms import confidence_rank
        self.assertEqual([confidence_rank(x) for x in ("10", "50", "90", "h", "l")], [0, 1, 2, 2, 0])


class FakeWsServer:
    """Accepts one WebSocket client; runs `script(conn, state)` after the handshake."""

    def __init__(self, script):
        self.sock = socket.socket(); self.sock.bind(("127.0.0.1", 0)); self.sock.listen(1)
        self.url = f"ws://127.0.0.1:{self.sock.getsockname()[1]}/v0/stream"
        self.received, self.script = [], script
        threading.Thread(target=self._serve, daemon=True).start()

    @staticmethod
    def frame(op, payload=b"", fin=True):
        n = len(payload)
        head = bytes([(0x80 if fin else 0) | op])
        head += bytes([n]) if n < 126 else bytes([126]) + struct.pack(">H", n) if n < 65536 else bytes([127]) + struct.pack(">Q", n)
        return head + payload

    def read_frame(self, conn):
        buf = b""
        while len(buf) < 2: buf += conn.recv(2 - len(buf))
        n, masked = buf[1] & 0x7F, buf[1] & 0x80
        if n == 126: n = struct.unpack(">H", conn.recv(2))[0]
        mask = conn.recv(4) if masked else b"\0\0\0\0"
        data = b""
        while len(data) < n: data += conn.recv(n - len(data))
        return buf[0] & 0x0F, bytes(c ^ mask[i % 4] for i, c in enumerate(data)), bool(masked)

    def _serve(self):
        conn, _ = self.sock.accept()
        try:
            req = b""
            while b"\r\n\r\n" not in req: req += conn.recv(4096)
            key = [l.split(b": ")[1] for l in req.split(b"\r\n") if l.lower().startswith(b"sec-websocket-key")][0].decode()
            accept = base64.b64encode(hashlib.sha1((key + GUID).encode()).digest()).decode()
            conn.sendall(f"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {accept}\r\n\r\n".encode())
            self.script(conn, self)
        except OSError:
            pass
        finally:
            conn.close(); self.sock.close()


class WebSocketTests(unittest.TestCase):
    def test_text_ping_fragments_large_and_masking(self):
        big = "x" * 70000
        def script(conn, srv):
            conn.sendall(srv.frame(1, b"hello"))
            conn.sendall(srv.frame(9, b"p"))                              # ping -> client must pong
            conn.sendall(srv.frame(1, b"frag", fin=False) + srv.frame(0, b"ment"))
            conn.sendall(srv.frame(1, big.encode()))
            op, data, masked = srv.read_frame(conn); srv.received.append((op, data, masked))  # pong
            op, data, masked = srv.read_frame(conn); srv.received.append((op, data, masked))  # text
            conn.sendall(srv.frame(8))
        srv = FakeWsServer(script)
        ws = WebSocketClient(srv.url); ws.connect()
        self.assertEqual(ws.recv(5), "hello")
        self.assertEqual(ws.recv(5), "fragment")
        self.assertEqual(ws.recv(5), big)
        ws.send_text("subscribe")
        with self.assertRaises(WebSocketError):
            ws.recv(5)
        ws.close()
        self.assertEqual(srv.received[0], (0xA, b"p", True))
        self.assertEqual(srv.received[1], (0x1, b"subscribe", True))     # client frames are masked

    def test_timeout_keeps_partial_frame(self):
        def script(conn, srv):
            f = srv.frame(1, b"slow message")
            conn.sendall(f[:5]); import time; time.sleep(0.6); conn.sendall(f[5:]); time.sleep(0.3)
        srv = FakeWsServer(script)
        ws = WebSocketClient(srv.url); ws.connect()
        with self.assertRaises(TimeoutError):
            ws.recv(0.2)
        self.assertEqual(ws.recv(3), "slow message")                      # nothing was lost
        ws.close()

    def test_bad_handshake(self):
        s = socket.socket(); s.bind(("127.0.0.1", 0)); s.listen(1)
        def serve():
            c, _ = s.accept(); c.recv(4096); c.sendall(b"HTTP/1.1 403 Forbidden\r\n\r\n"); c.close()
        threading.Thread(target=serve, daemon=True).start()
        with self.assertRaises(WebSocketError):
            WebSocketClient(f"ws://127.0.0.1:{s.getsockname()[1]}/").connect()
        s.close()


def position(mmsi, lat, lon, name="SHIP ONE", sog=10.0, cog=90.0, kind="PositionReport"):
    return {"MessageType": kind, "MetaData": {"MMSI": mmsi, "ShipName": name + "  ", "latitude": lat, "longitude": lon},
            "Message": {kind: {"UserID": mmsi, "Sog": sog, "Cog": cog, "TrueHeading": 511, "NavigationalStatus": 0,
                               "Latitude": lat, "Longitude": lon}}}


class AisTests(unittest.TestCase):
    def feed(self, opts=None):
        with mock.patch.dict(os.environ, {"AISSTREAM_API_KEY": "aiskey-123456"}):
            return REGISTRY["ais"](None, opts)

    def test_position_and_static_merge(self):
        f = self.feed()
        self.assertIsNone(f.handle({"MessageType": "ShipStaticData", "MetaData": {"MMSI": 7},
            "Message": {"ShipStaticData": {"Type": 80, "Name": "BIG TANKER ", "Destination": "TAMPA ", "CallSign": "WXYZ",
                                           "ImoNumber": 123, "Dimension": {"A": 100, "B": 50}}}}))
        ev = f.handle(position(7, 27.8, -82.6, name=""), now=100.0)
        self.assertEqual((ev.uid, ev.type, ev.callsign), ("exerciser-ais-7", "a-n-S-X-M", "BIG TANKER"))
        for part in ("MMSI 7", "tanker", "call WXYZ", "IMO 123", "under way (engine)", "10.0 kt", "to TAMPA", "150 m"):
            self.assertIn(part, ev.remarks)
        self.assertAlmostEqual(ev.speed_ms, 10 * 0.514444, places=2)
        self.assertEqual(ev.course, 90.0)

    def test_filters_and_rate_limit(self):
        f = self.feed({"min_update_seconds": 15})
        self.assertIsNone(f.handle(position(1, 91.0, 181.0)))                        # "not available"
        self.assertIsNone(f.handle({"MessageType": "SubscriptionConfirmation"}))
        self.assertIsNotNone(f.handle(position(1, 27.8, -82.6), now=0))
        self.assertIsNone(f.handle(position(1, 27.8, -82.6), now=5))                 # too soon
        self.assertIsNotNone(f.handle(position(1, 27.8, -82.6), now=20))
        ev = f.handle(position(2, 27.8, -82.6, sog=102.3, cog=360.0), now=0)         # "not available" speed/course
        self.assertIsNone(ev.speed_ms); self.assertIsNone(ev.course)
        self.assertEqual(ev.type, "a-n-S-X-M")
        self.assertIsNotNone(f.handle(position(3, 27.8, -82.6, kind="StandardClassBPositionReport"), now=0))

    def test_boxes_and_resubscribe_logic(self):
        f = self.feed({"radius_km": 30})
        box = f.boxes([AREA])[0]
        self.assertTrue(box[0][0] < 27.9 < box[1][0] and box[0][1] < -82.6 < box[1][1])   # [[s,w],[n,e]]
        self.assertLess(box[1][0] - box[0][0], 0.6)                                       # clamped to radius_km
        f._subscribed = [(AREA.lat, AREA.lon)]
        self.assertFalse(f._moved([AREA]))
        self.assertTrue(f._moved([Area("a", 28.5, -82.6, 50)]))

    def test_run_end_to_end_against_fake_server(self):
        sub = []
        def script(conn, srv):
            op, data, _ = srv.read_frame(conn); sub.append(json.loads(data))
            conn.sendall(srv.frame(1, json.dumps({"MessageType": "SubscriptionConfirmation"}).encode()))
            conn.sendall(srv.frame(1, json.dumps(position(99, 27.9, -82.6)).encode()))
            import time; time.sleep(1.5)
        srv = FakeWsServer(script)
        f = self.feed({"url": srv.url})
        got, stop = [], threading.Event()
        threading.Timer(1.2, stop.set).start()
        f.run(StreamContext(areas=lambda: [AREA], emit=got.extend, stop=stop))
        self.assertEqual([e.uid for e in got], ["exerciser-ais-99"])
        self.assertEqual(sub[0]["APIKey"], "aiskey-123456")
        self.assertIn("PositionReport", sub[0]["FilterMessageTypes"])
        self.assertEqual(len(sub[0]["BoundingBoxes"]), 1)

    def test_exerciser_once_mode_runs_stream_feed(self):
        def script(conn, srv):
            srv.read_frame(conn)
            conn.sendall(srv.frame(1, json.dumps(position(5, 27.9, -82.6)).encode()))
            import time; time.sleep(1.5)
        srv = FakeWsServer(script)
        cfg = Config(areas=[AREA], run=RunConfig(send_rate=0), identity=IdentityConfig(send_pli=False),
                     feeds={"ais": {"url": srv.url, "once_seconds": 1}})
        import io
        out = io.StringIO()
        with mock.patch.dict(os.environ, {"AISSTREAM_API_KEY": "aiskey-123456"}):
            ex = Exerciser(cfg, StdoutSink(out), None, once=True)
            ex.run()
        self.assertEqual(ex.sent["ais"], 1)
        self.assertIn('uid="exerciser-ais-5"', out.getvalue())


class DoctorTests(unittest.TestCase):
    def test_doctor_reports_without_network_feeds(self):
        import contextlib, io
        from tak_feeds.doctor import run_doctor
        srv = socket.socket(); srv.bind(("127.0.0.1", 0)); srv.listen(5)
        cfg = Config(areas=[AREA], server=ServerConfig(host="127.0.0.1", port=srv.getsockname()[1], protocol="tcp"),
                     feeds={"adsb": {"enabled": False}, "ais": {}}, keys=KeysConfig(file=None))
        out = io.StringIO()
        with mock.patch.dict(os.environ, {}, clear=True), contextlib.redirect_stdout(out):
            code = run_doctor(cfg)
        srv.close()
        text = out.getvalue()
        self.assertIn("reachable (plain TCP)", text)
        self.assertIn("AISSTREAM_API_KEY", text)
        self.assertIn("skipped", text)
        self.assertEqual(code, 1)                                         # nothing can run -> problem reported


if __name__ == "__main__":
    unittest.main()

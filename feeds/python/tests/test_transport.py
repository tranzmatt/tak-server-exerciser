import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path

from tak_feeds.config import Config, IdentityConfig, RunConfig, ServerConfig
from tak_feeds.exerciser import Exerciser
from tak_feeds.feeds import Area
from tak_feeds.transport import StdoutSink, TakConnection


class Collector:
    """Tiny server that records everything a client sends; optional TLS with client auth."""

    def __init__(self, ctx=None):
        self.ctx, self.data, self.peer_cert = ctx, b"", None
        self.sock = socket.socket()
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(1)
        self.port = self.sock.getsockname()[1]
        self.done = threading.Event()
        threading.Thread(target=self._serve, daemon=True).start()

    def _serve(self):
        try:
            conn, _ = self.sock.accept()
            if self.ctx:
                conn = self.ctx.wrap_socket(conn, server_side=True)
                self.peer_cert = conn.getpeercert()
            conn.sendall(b"<event/>")  # server-to-client traffic must be drained, not break us
            while chunk := conn.recv(4096):
                self.data += chunk
        except (OSError, ssl.SSLError):
            pass
        finally:
            self.sock.close()
            self.done.set()


class TcpTests(unittest.TestCase):
    def test_send_over_plain_tcp(self):
        srv = Collector()
        conn = TakConnection(ServerConfig(host="127.0.0.1", port=srv.port, protocol="tcp"))
        self.assertTrue(conn.send(b"<event uid='1'/>"))
        self.assertTrue(conn.send(b"<event uid='2'/>"))
        conn.close()
        self.assertTrue(srv.done.wait(5))
        self.assertEqual(srv.data, b"<event uid='1'/><event uid='2'/>")

    def test_connection_refused_backs_off(self):
        s = socket.socket(); s.bind(("127.0.0.1", 0)); port = s.getsockname()[1]; s.close()
        conn = TakConnection(ServerConfig(host="127.0.0.1", port=port, protocol="tcp"))
        self.assertFalse(conn.send(b"x"))
        self.assertFalse(conn.send(b"x"))  # inside backoff window: no new attempt
        self.assertEqual(conn.connects, 0)


@unittest.skipUnless(shutil.which("openssl"), "openssl CLI needed")
class TlsTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        d = Path(cls.tmp.name)

        def ssl_(*a):
            subprocess.run(["openssl", *a], cwd=d, check=True, capture_output=True)

        ssl_("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", "ca.key", "-out", "ca.pem",
             "-subj", "/CN=test-ca", "-days", "2")
        for name in ("server", "client"):
            ssl_("req", "-newkey", "rsa:2048", "-nodes", "-keyout", f"{name}.key", "-out", f"{name}.csr",
                 "-subj", f"/CN={name}")
            ssl_("x509", "-req", "-in", f"{name}.csr", "-CA", "ca.pem", "-CAkey", "ca.key",
                 "-CAcreateserial", "-out", f"{name}.pem", "-days", "2")
        ssl_("pkcs12", "-export", "-in", "client.pem", "-inkey", "client.key", "-out", "client.p12",
             "-passout", "pass:testpw")
        cls.d = d

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def _server(self):
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(self.d / "server.pem", self.d / "server.key")
        ctx.verify_mode = ssl.CERT_REQUIRED
        ctx.load_verify_locations(self.d / "ca.pem")
        return Collector(ctx)

    def _roundtrip(self, **cfg):
        srv = self._server()
        conn = TakConnection(ServerConfig(host="127.0.0.1", port=srv.port, ca_file=str(self.d / "ca.pem"), **cfg))
        ok = conn.send(b"<event/>")
        conn.close()
        srv.done.wait(5)
        return ok, srv

    def test_mtls_with_pem(self):
        ok, srv = self._roundtrip(cert_file=str(self.d / "client.pem"), key_file=str(self.d / "client.key"))
        self.assertTrue(ok)
        self.assertEqual(srv.data, b"<event/>")
        self.assertEqual(dict(x[0] for x in srv.peer_cert["subject"])["commonName"], "client")

    def test_mtls_with_p12(self):
        import os
        os.environ["TAK_P12_PASSWORD"] = "testpw"
        self.addCleanup(os.environ.pop, "TAK_P12_PASSWORD", None)
        ok, srv = self._roundtrip(p12_file=str(self.d / "client.p12"))
        self.assertTrue(ok)
        self.assertEqual(srv.data, b"<event/>")

    def test_no_client_cert_is_rejected(self):
        ok, srv = self._roundtrip()
        # TLS 1.3 may accept the write before the server rejects; either way no data arrives.
        self.assertEqual(srv.data, b"")


class ExerciserTests(unittest.TestCase):
    def test_once_run_sends_through_sink(self):
        import io

        class Http:
            def get_json(self, url, params=None):
                return {"ac": [{"hex": "aa", "lat": 1.0, "lon": 2.0, "flight": "T1"}]}

        cfg = Config(areas=[Area("a", 1, 2, 50)], run=RunConfig(send_rate=0),
                     identity=IdentityConfig(send_pli=True), feeds={"adsb": {}})
        out = io.StringIO()
        ex = Exerciser(cfg, StdoutSink(out), Http(), once=True)
        ex.run()
        self.assertEqual(ex.sent["adsb"], 1)
        self.assertEqual(ex.sent["pli"], 1)
        self.assertIn('uid="exerciser-adsb-aa"', out.getvalue())

    def test_failed_poll_counted_not_fatal(self):
        class Boom:
            def get_json(self, *a, **k):
                raise RuntimeError("offline")

        cfg = Config(areas=[Area("a", 1, 2, 50)], run=RunConfig(send_rate=0),
                     identity=IdentityConfig(send_pli=False), feeds={"usgs": {}})
        ex = Exerciser(cfg, StdoutSink(open("/dev/null", "w")), Boom(), once=True)
        ex.run()
        self.assertEqual(ex.errors["usgs"], 1)


if __name__ == "__main__":
    unittest.main()


class P12ErrorTests(unittest.TestCase):
    def test_unreadable_p12_is_reported_as_such(self):
        import os
        from tak_feeds.transport import TransportError, build_ssl_context
        os.environ["TAK_P12_PASSWORD"] = "x"
        self.addCleanup(os.environ.pop, "TAK_P12_PASSWORD", None)
        with self.assertRaises(TransportError) as cm:
            build_ssl_context(ServerConfig(p12_file="/nonexistent/client.p12", tls_verify="none"))
        self.assertIn("no such file", str(cm.exception))
        self.assertNotIn("wrong password", str(cm.exception))

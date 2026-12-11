import contextlib
from datetime import datetime
import io
import socket
import ssl
import threading
import unittest
from unittest import mock
import xml.etree.ElementTree as ET

import tak_exerciser


class ExerciserTests(unittest.TestCase):
    def test_event_has_valid_cot_fields_and_escaped_values(self):
        event = ET.fromstring(tak_exerciser.make_event("id&1", "Test <1>", 1.25, -2.5, 120))
        self.assertEqual(event.get("uid"), "id&1")
        self.assertEqual(event.find("detail/contact").get("callsign"), "Test <1>")
        self.assertEqual(event.find("point").get("lat"), "1.250000")
        start = datetime.fromisoformat(event.get("time").replace("Z", "+00:00"))
        stale = datetime.fromisoformat(event.get("stale").replace("Z", "+00:00"))
        self.assertEqual((stale - start).total_seconds(), 120)

    def test_sends_events_over_tcp(self):
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            listener.settimeout(5)
            received = []

            def receive():
                with listener.accept()[0] as connection:
                    connection.settimeout(5)
                    with connection.makefile("rb") as stream:
                        received.extend(stream.readlines())

            thread = threading.Thread(target=receive, daemon=True)
            thread.start()
            args = tak_exerciser.parse_args([
                "--host", "127.0.0.1", "--port", str(listener.getsockname()[1]),
                "--count", "3", "--clients", "2", "--interval", "0", "--seed", "1",
                "--lat", "90", "--lon", "180",
            ])
            with contextlib.redirect_stdout(io.StringIO()):
                tak_exerciser.run(args)
            thread.join(5)
            self.assertFalse(thread.is_alive())
        events = [ET.fromstring(line) for line in received]
        self.assertEqual(len(events), 3)
        self.assertEqual(events[0].get("uid"), events[2].get("uid"))
        self.assertNotEqual(events[0].get("uid"), events[1].get("uid"))
        for event in events:
            point = event.find("point")
            self.assertTrue(-90 <= float(point.get("lat")) <= 90)
            self.assertTrue(-180 <= float(point.get("lon")) <= 180)

    def test_rejects_invalid_options(self):
        for options in [
            ["--port", "65536"], ["--count", "0"], ["--interval", "-1"],
            ["--lat", "nan"], ["--lon", "181"], ["--timeout", "0"],
            ["--cert-file", "client.pem"], ["--ca-file", "ca.pem"],
            ["--tls", "--key-file", "client.key"],
        ]:
            with self.subTest(options=options), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit):
                    tak_exerciser.parse_args(["--host", "localhost"] + options)

    def test_tls_configures_verification_and_client_certificate(self):
        args = tak_exerciser.parse_args([
            "--host", "tak.example.com", "--tls", "--ca-file", "ca.pem",
            "--cert-file", "client.pem", "--key-file", "client.key", "--count", "1",
        ])
        with mock.patch.object(tak_exerciser.ssl, "create_default_context") as create_context, \
                mock.patch.object(tak_exerciser.socket, "create_connection") as connect, \
                contextlib.redirect_stdout(io.StringIO()):
            tak_exerciser.run(args)
        create_context.assert_called_once_with(cafile="ca.pem")
        context = create_context.return_value
        self.assertEqual(context.minimum_version, ssl.TLSVersion.TLSv1_2)
        context.load_cert_chain.assert_called_once_with("client.pem", "client.key")
        context.wrap_socket.assert_called_once_with(
            connect.return_value.__enter__.return_value, server_hostname="tak.example.com"
        )


if __name__ == "__main__":
    unittest.main()

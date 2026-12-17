import gzip
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from tak_feeds.http import Http


class Zipping(BaseHTTPRequestHandler):
    def do_GET(self):
        asked = "gzip" in (self.headers.get("Accept-Encoding") or "")
        body = gzip.compress(b'{"hello": "w"}') if asked else b'{"hello": "not asked"}'
        self.send_response(200)
        if asked:
            self.send_header("Content-Encoding", "gzip")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


class HttpTests(unittest.TestCase):
    def test_asks_for_compression_and_unpacks_it(self):
        server = ThreadingHTTPServer(("127.0.0.1", 0), Zipping)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        url = f"http://127.0.0.1:{server.server_address[1]}/"
        self.assertEqual(Http().get_json(url), {"hello": "w"})


if __name__ == "__main__":
    unittest.main()

"""Minimal RFC 6455 WebSocket client (text frames, ping/pong, fragmentation). Standard library only."""

from __future__ import annotations

import base64
import hashlib
import os
import socket
import ssl
import struct
from urllib.parse import urlsplit

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


class WebSocketError(ConnectionError):
    pass


class WebSocketClient:
    def __init__(self, url: str, connect_timeout: float = 10.0, ssl_context: ssl.SSLContext | None = None):
        u = urlsplit(url)
        if u.scheme not in ("ws", "wss"):
            raise ValueError(f"not a websocket URL: {u.scheme}")
        self.secure = u.scheme == "wss"
        self.host = u.hostname
        self.port = u.port or (443 if self.secure else 80)
        self.path = (u.path or "/") + (f"?{u.query}" if u.query else "")
        self.connect_timeout = connect_timeout
        self.ssl_context = ssl_context
        self.sock: socket.socket | None = None
        self._buf = b""
        self._parts: list[bytes] = []

    def connect(self) -> None:
        raw = socket.create_connection((self.host, self.port), timeout=self.connect_timeout)
        try:
            if self.secure:
                ctx = self.ssl_context or ssl.create_default_context()
                sock = ctx.wrap_socket(raw, server_hostname=self.host)
            else:
                sock = raw
            key = base64.b64encode(os.urandom(16)).decode()
            sock.sendall((f"GET {self.path} HTTP/1.1\r\nHost: {self.host}\r\nUpgrade: websocket\r\n"
                          f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\n"
                          "Sec-WebSocket-Version: 13\r\n\r\n").encode())
            buf = b""
            while b"\r\n\r\n" not in buf:
                chunk = sock.recv(4096)
                if not chunk or len(buf) > 65536:
                    raise WebSocketError("connection closed during handshake")
                buf += chunk
            head, _, rest = buf.partition(b"\r\n\r\n")
            lines = head.decode("latin-1").split("\r\n")
            parts = lines[0].split()
            if len(parts) < 2 or parts[1] != "101":
                raise WebSocketError(f"handshake refused: {lines[0]}")
            headers = {k.strip().lower(): v.strip() for k, v in (l.split(":", 1) for l in lines[1:] if ":" in l)}
            expected = base64.b64encode(hashlib.sha1((key + GUID).encode()).digest()).decode()
            if headers.get("sec-websocket-accept") != expected:
                raise WebSocketError("bad Sec-WebSocket-Accept")
        except BaseException:
            raw.close()
            raise
        self.sock, self._buf, self._parts = sock, rest, []

    # -- sending ---------------------------------------------------------------
    def _send_frame(self, opcode: int, payload: bytes) -> None:
        n = len(payload)
        head = bytes([0x80 | opcode])
        if n < 126:
            head += bytes([0x80 | n])
        elif n < 65536:
            head += bytes([0x80 | 126]) + struct.pack(">H", n)
        else:
            head += bytes([0x80 | 127]) + struct.pack(">Q", n)
        mask = os.urandom(4)
        self.sock.sendall(head + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))

    def send_text(self, text: str) -> None:
        self._send_frame(0x1, text.encode("utf-8"))

    # -- receiving -------------------------------------------------------------
    def _parse(self):
        b = self._buf
        if len(b) < 2:
            return None
        fin, op, masked, n, i = b[0] & 0x80, b[0] & 0x0F, b[1] & 0x80, b[1] & 0x7F, 2
        if n == 126:
            if len(b) < 4:
                return None
            n, i = struct.unpack(">H", b[2:4])[0], 4
        elif n == 127:
            if len(b) < 10:
                return None
            n, i = struct.unpack(">Q", b[2:10])[0], 10
        mask = b""
        if masked:
            if len(b) < i + 4:
                return None
            mask, i = b[i:i + 4], i + 4
        if len(b) < i + n:
            return None
        payload = b[i:i + n]
        if masked:
            payload = bytes(c ^ mask[k % 4] for k, c in enumerate(payload))
        self._buf = b[i + n:]
        return bool(fin), op, payload

    def recv(self, timeout: float | None = None) -> str:
        """Next complete text/binary message. Raises TimeoutError if none arrives in time."""
        self.sock.settimeout(timeout)
        while True:
            frame = self._parse()
            if frame is None:
                chunk = self.sock.recv(65536)  # TimeoutError propagates; buffered bytes are kept
                if not chunk:
                    raise WebSocketError("connection closed")
                self._buf += chunk
                continue
            fin, op, payload = frame
            if op == 0x9:
                self._send_frame(0xA, payload)
            elif op == 0x8:
                raise WebSocketError("server closed the connection")
            elif op in (0x0, 0x1, 0x2):
                self._parts.append(payload)
                if fin:
                    data, self._parts = b"".join(self._parts), []
                    return data.decode("utf-8", "replace")

    def close(self) -> None:
        if self.sock is None:
            return
        try:
            self._send_frame(0x8, b"")
        except OSError:
            pass
        for op in (lambda: self.sock.shutdown(socket.SHUT_RDWR), self.sock.close):
            try:
                op()
            except OSError:
                pass
        self.sock = None

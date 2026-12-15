"""Sinks that CoT bytes are written to: a TAK Server connection or stdout (dry run)."""

from __future__ import annotations

import logging
import os
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path
from typing import Protocol

from .config import ServerConfig

log = logging.getLogger(__name__)


class Sink(Protocol):
    def send(self, data: bytes) -> bool: ...
    def close(self) -> None: ...


class StdoutSink:
    """Dry-run sink: prints each event, never touches the network."""

    def __init__(self, stream=None):
        self.stream = stream or sys.stdout

    def send(self, data: bytes) -> bool:
        self.stream.write(data.decode("utf-8") + "\n")
        self.stream.flush()
        return True

    def close(self) -> None:
        pass


class TransportError(RuntimeError):
    pass


def _p12_to_pem(p12: str, password: str, outdir: Path) -> tuple[str, str]:
    """Convert a PKCS#12 bundle to PEM cert chain + key using the openssl CLI."""
    cert, key = outdir / "client.pem", outdir / "client.key"
    if not os.access(p12, os.R_OK):
        why = "no such file" if not os.path.exists(p12) else f"permission denied (running as uid {os.getuid()})"
        raise TransportError(f"cannot read {p12}: {why}. In Docker, set PUID/PGID to the file owner or loosen its mode")

    def run(args: list[str]) -> bytes:
        last = b""
        for legacy in (["-legacy"], []):  # OpenSSL 3 needs -legacy for old p12 ciphers
            proc = subprocess.run(
                ["openssl", "pkcs12", *legacy, "-in", p12, "-passin", "env:TAK_EXER_P12_PW", *args],
                capture_output=True,
                env={**os.environ, "TAK_EXER_P12_PW": password},
            )
            if proc.returncode == 0:
                return proc.stdout
            last = proc.stderr
        raise TransportError(f"openssl could not read {p12} (wrong password?): {last.decode(errors='replace').strip()}")

    cert.write_bytes(run(["-nokeys"]))
    key.write_bytes(run(["-nocerts", "-nodes"]))
    return str(cert), str(key)


def build_ssl_context(cfg: ServerConfig) -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    if cfg.tls_verify == "none":
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
    else:
        ctx.check_hostname = cfg.tls_verify == "full"
        ctx.verify_mode = ssl.CERT_REQUIRED
        if cfg.ca_file:
            ctx.load_verify_locations(cfg.ca_file)
        else:
            ctx.load_default_certs()
    if cfg.p12_file:
        password = os.environ.get(cfg.p12_password_env)
        if password is None:
            raise TransportError(f"set the {cfg.p12_password_env} environment variable to the .p12 password")
        with tempfile.TemporaryDirectory(prefix="tak-exer-") as tmp:  # 0700, removed right after loading
            cert, key = _p12_to_pem(cfg.p12_file, password, Path(tmp))
            ctx.load_cert_chain(cert, key)
    elif cfg.cert_file and cfg.key_file:
        ctx.load_cert_chain(cfg.cert_file, cfg.key_file)
    return ctx


class TakConnection:
    """A streaming CoT connection to TAK Server with automatic reconnect."""

    def __init__(self, cfg: ServerConfig, max_backoff: float = 30.0):
        self.cfg = cfg
        self.max_backoff = max_backoff
        self._ctx = build_ssl_context(cfg) if cfg.protocol == "tls" else None
        self._sock: socket.socket | None = None
        self._rx: threading.Thread | None = None
        self._lock = threading.Lock()
        self._backoff = 1.0
        self._next_attempt = 0.0
        self._closed = False
        self.bytes_in = 0
        self.connects = 0

    # -- connection management -------------------------------------------------
    def _connect(self) -> None:
        raw = socket.create_connection((self.cfg.host, self.cfg.port), timeout=self.cfg.connect_timeout)
        try:
            sock = self._ctx.wrap_socket(raw, server_hostname=self.cfg.host) if self._ctx else raw
        except Exception:
            raw.close()
            raise
        sock.settimeout(None)
        self._sock = sock
        self.connects += 1
        self._backoff = 1.0
        self._rx = threading.Thread(target=self._drain, args=(sock,), daemon=True, name="tak-rx")
        self._rx.start()
        log.info("connected to %s:%s (%s)", self.cfg.host, self.cfg.port, self.cfg.protocol)

    def _drop(self, sock: socket.socket | None) -> None:
        if sock is not None:
            # shutdown() first: close() alone neither wakes the reader thread blocked in
            # recv() nor sends FIN while that call still holds the file descriptor.
            for op in (lambda: sock.shutdown(socket.SHUT_RDWR), sock.close):
                try:
                    op()
                except OSError:
                    pass
        if self._sock is sock:
            self._sock = None

    def _drain(self, sock: socket.socket) -> None:
        """Read and discard what the server sends so its buffers never fill."""
        try:
            while True:
                chunk = sock.recv(65536)
                if not chunk:
                    break
                self.bytes_in += len(chunk)
        except OSError:
            pass
        with self._lock:
            if self._sock is sock and not self._closed:
                log.warning("server closed the connection")
            self._drop(sock)

    # -- Sink API --------------------------------------------------------------
    def send(self, data: bytes) -> bool:
        with self._lock:
            if self._closed:
                return False
            if self._sock is None:
                if time.monotonic() < self._next_attempt:
                    return False
                try:
                    self._connect()
                except (OSError, ssl.SSLError) as exc:
                    self._next_attempt = time.monotonic() + self._backoff
                    log.warning("connect failed (%s); retrying in %.0fs", exc, self._backoff)
                    self._backoff = min(self._backoff * 2, self.max_backoff)
                    return False
            try:
                self._sock.sendall(data)
                return True
            except OSError as exc:
                log.warning("send failed (%s); will reconnect", exc)
                self._drop(self._sock)
                return False

    def close(self, grace: float = 3.0) -> None:
        """Flush and close. Half-closes our side, then reads until the server's FIN.

        Closing with unread inbound data makes the kernel send RST, which can make the
        server discard the last events we sent.
        """
        with self._lock:
            self._closed = True
            sock, rx = self._sock, self._rx
        if sock is not None:
            try:
                socket.socket.shutdown(sock, socket.SHUT_WR)  # bypass SSLSocket.shutdown
            except OSError:
                pass
            if rx is not None:
                rx.join(grace)
        with self._lock:
            self._drop(sock)

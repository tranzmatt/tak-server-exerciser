"""Minimal JSON-over-HTTPS client used by feeds (injectable for tests)."""

from __future__ import annotations

import json
import re
import urllib.parse
import urllib.request

USER_AGENT = "tak-server-exerciser/0.1 (open-source TAK test tool)"


class HttpError(RuntimeError):
    pass


_SECRET_PARAM = re.compile(r"([?&](?:key|api_?key|token|access_token)=)[^&\s]+", re.IGNORECASE)


_SECRETS: set[str] = set()


def register_secret(value: str | None) -> None:
    """Remember a secret so redact() masks it wherever it appears (query string, URL path, ...)."""
    if value and len(value) >= 6:
        _SECRETS.add(value)


def redact(text: str) -> str:
    """Hide API keys so they never reach logs or error messages."""
    for secret in _SECRETS:
        text = text.replace(secret, "***")
    return _SECRET_PARAM.sub(r"\1***", text)


class Http:
    def __init__(self, user_agent: str = USER_AGENT, timeout: float = 20.0):
        self.user_agent = user_agent
        self.timeout = timeout

    def _get(self, url: str, params: dict | None, accept: str) -> bytes:
        if params:
            url = f"{url}?{urllib.parse.urlencode(params)}"
        req = urllib.request.Request(url, headers={"User-Agent": self.user_agent, "Accept": accept})
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                return resp.read()
        except Exception as exc:  # network, HTTP status
            raise HttpError(redact(f"GET {url} failed: {exc}")) from None

    def get_json(self, url: str, params: dict | None = None):
        body = self._get(url, params, "application/json")
        try:
            return json.loads(body)
        except ValueError as exc:
            raise HttpError(redact(f"GET {url} returned invalid JSON: {exc}")) from None

    def get_text(self, url: str, params: dict | None = None) -> str:
        return self._get(url, params, "text/csv, text/plain").decode("utf-8", "replace")

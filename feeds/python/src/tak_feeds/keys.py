"""API-key discovery: environment first, then an optional plain NAME=value file.

The file is *parsed*, never executed, and only the variable names the program asks for are
read. Values are never logged.  Supported lines: ``NAME=value``, ``export NAME=value``,
with optional single or double quotes.  Lines that need shell expansion are ignored.
"""

from __future__ import annotations

import logging
import os
import re
from pathlib import Path

log = logging.getLogger(__name__)
_LINE = re.compile(r"^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)$")


def parse_keys_file(path: str | Path, wanted: set[str]) -> dict[str, str]:
    found: dict[str, str] = {}
    try:
        text = Path(path).expanduser().read_text(encoding="utf-8", errors="replace")
    except OSError as exc:
        log.warning("keys file %s unreadable: %s", path, exc.strerror or exc)
        return found
    for line in text.splitlines():
        m = _LINE.match(line)
        if not m or m.group(1) not in wanted:
            continue
        name, raw = m.group(1), m.group(2).strip()
        if raw[:1] in ("'", '"'):
            end = raw.find(raw[0], 1)          # text up to the closing quote; anything after (a comment) is dropped
            if end < 0:
                log.warning("keys file: %s has an unterminated quote; ignoring it", name)
                continue
            value = raw[1:end]
        else:
            value = re.split(r"\s+#", raw, maxsplit=1)[0].strip()
        if "$(" in value or "`" in value or "${" in value or value.startswith("$"):
            log.warning("keys file: %s uses shell expansion, which is not supported; ignoring it", name)
            continue
        if value:
            found[name] = value
    return found


def load_keys(wanted: set[str], keys_file: str | None = None, environ=None) -> dict[str, str | None]:
    """Make wanted keys available in ``environ``. Returns name -> "env" | "file" | None."""
    environ = os.environ if environ is None else environ
    sources: dict[str, str | None] = {}
    from_file = parse_keys_file(keys_file, wanted) if keys_file else {}
    for name in sorted(wanted):
        if environ.get(name):
            sources[name] = "env"
        elif name in from_file:
            environ[name] = from_file[name]
            sources[name] = "file"
        else:
            sources[name] = None
    return sources

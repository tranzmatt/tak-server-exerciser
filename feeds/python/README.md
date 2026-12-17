# tak-server-exerciser (Python)

Standalone script that feeds a TAK Server with live public-data CoT.
See the [top-level README](../README.md) for usage and the [feed contract](../docs/feeds.md).

Python 3.11 or later. From this folder:

    python3 -m venv .venv && . .venv/bin/activate
    pip install -e . && cp config.example.toml config.toml
    tak-feeds run -c config.toml --dry-run --once

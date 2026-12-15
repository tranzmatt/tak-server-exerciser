#!/usr/bin/env python3
"""Generate the golden files the Java core is tested against, from the Python tak-feeds tool.

Run from anywhere:  python3 takx/tools/gen_golden.py
Writes takx/core/src/test/resources/golden/*.  CI re-runs this and fails if the output differs from
what is committed, so the Python tool and the Java core cannot drift apart unnoticed.
"""
from __future__ import annotations

import json
import sys
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "feeds" / "python" / "src"))

from tak_feeds.cot import CotEvent  # noqa: E402

RES = ROOT / "takx" / "core" / "src" / "test" / "resources"
GOLDEN = RES / "golden"
FIXTURES = ROOT / "feeds" / "python" / "tests" / "fixtures"
NOW = datetime(2026, 1, 1, 0, 0, 0, 123456, tzinfo=timezone.utc)  # keep in sync with GoldenSupport.NOW in the Java tests


def write_lines(path: Path, lines: list[str]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("".join(line + "\n" for line in lines), encoding="utf-8", newline="\n")


def cot_cases() -> None:
    lines = []
    for case in json.loads((RES / "cot_cases.json").read_text(encoding="utf-8")):
        fields = {k: v for k, v in case.items() if k != "name"}
        lines.append(CotEvent(**fields).to_xml(NOW).decode("utf-8").replace("\n", "\\n").replace("\t", "\\t"))
    write_lines(GOLDEN / "cot_cases.xml", lines)


def main() -> None:
    cot_cases()
    for extra in sorted(Path(__file__).parent.glob("gen_golden_*.py")):  # per-feed generators added by later tasks
        exec(compile(extra.read_text(), str(extra), "exec"), {"__name__": "gen", "ROOT": ROOT, "NOW": NOW,
                                                                 "GOLDEN": GOLDEN, "FIXTURES": FIXTURES,
                                                                 "write_lines": write_lines})


if __name__ == "__main__":
    main()

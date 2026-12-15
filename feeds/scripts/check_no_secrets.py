#!/usr/bin/env python3
"""Fail if a secret (key, certificate, credentials file) is about to be committed.

  python3 feeds/scripts/check_no_secrets.py --staged        # what `git commit` would record (pre-commit hook)
  python3 feeds/scripts/check_no_secrets.py                 # every tracked file (used by CI)
  python3 feeds/scripts/check_no_secrets.py --install-hook  # install it as .git/hooks/pre-commit

It checks (1) file names that should never be committed, (2) private-key blocks and
`NAME_KEY = "long-value"` style assignments, and (3) the *actual* secret values found in your
environment and in ~/.bashrc.keys, so a key pasted into a file by accident is caught even if it
looks harmless.  Add `# secretscan: allow` to a line to ignore a false positive.
Findings never print the secret itself.
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
from pathlib import Path

BAD_SUFFIXES = (".p12", ".pfx", ".jks", ".pem", ".key", ".crt", ".csr", ".keystore", ".der")
BAD_NAMES = {"config.toml", ".env", ".bashrc.keys", "tak-client-accounts.txt"}
BAD_NAME_ALLOW = {"config.example.toml"}
PRIVATE_KEY = re.compile(r"-----BEGIN (?:[A-Z]+ )?PRIVATE KEY-----")
ASSIGN = re.compile(r"""(?i)\b[A-Z0-9_]*(?:API_?KEY|MAP_?KEY|TOKEN|SECRET|PASSWORD|PASSWD)\b["']?\s*[:=]\s*["']?([A-Za-z0-9_\-+/=.!@#$%^&*]{16,})""")
ENV_NAME = re.compile(r"^[A-Z_]+$")  # a value that is just an upper-case name is an env var name, not a secret
PLACEHOLDER = re.compile(r"(?i)your|example|placeholder|changeme|xxxx|\.\.\.|<|\$\{?[A-Za-z_]|env|none|null|dummy|fake")
MIN_SECRET_LEN = 8
# Published defaults that are documented on purpose (TAK Server's stock keystore password), so they are
# not secrets. A password you choose yourself is still caught.
PUBLIC_DEFAULTS = {"atakatak"}
SECRET_ENV = re.compile(r"(?i)(API_?KEY|MAP_?KEY|TOKEN|SECRET|PASSWORD|PASSWD)$")


def git(*args: str) -> str:
    return subprocess.run(["git", *args], capture_output=True, text=True, check=True).stdout


def known_secrets() -> dict[str, str]:
    """Real secret values on this machine (never printed): environment plus the keys file."""
    found = {k: v for k, v in os.environ.items() if SECRET_ENV.search(k) and len(v) >= MIN_SECRET_LEN}
    keys_file = Path.home() / ".bashrc.keys"
    if keys_file.exists():
        for line in keys_file.read_text(errors="replace").splitlines():
            m = re.match(r"\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)=[\"']?([^\"'\s#]+)", line)
            if m and SECRET_ENV.search(m.group(1)) and len(m.group(2)) >= MIN_SECRET_LEN:
                found[m.group(1)] = m.group(2)
    return {k: v for k, v in found.items() if v not in PUBLIC_DEFAULTS}


def scan_file(path: str, text: str | None, secrets: dict[str, str]) -> list[str]:
    problems = []
    base = os.path.basename(path)
    if base not in BAD_NAME_ALLOW and (base in BAD_NAMES or base.endswith(BAD_SUFFIXES)):
        problems.append(f"{path}: file type that must not be committed ({base})")
    if text is None:
        return problems
    for n, line in enumerate(text.splitlines(), 1):
        if "secretscan: allow" in line:
            continue
        if PRIVATE_KEY.search(line):
            problems.append(f"{path}:{n}: private key block")
        m = ASSIGN.search(line)
        if m and not PLACEHOLDER.search(m.group(0)) and not ENV_NAME.match(m.group(1)):
            problems.append(f"{path}:{n}: looks like a hard-coded secret")
    for name, value in secrets.items():
        if value in text:
            problems.append(f"{path}: contains the real value of ${name}")
    return problems


def read_blob(spec: str) -> str | None:
    out = subprocess.run(["git", "show", spec], capture_output=True)
    return None if out.returncode or b"\0" in out.stdout[:4096] else out.stdout.decode("utf-8", "replace")


def install_hook() -> int:
    hook = Path(git("rev-parse", "--git-path", "hooks/pre-commit").strip())
    script = Path(__file__).resolve()
    hook.parent.mkdir(parents=True, exist_ok=True)
    hook.write_text(f'#!/bin/sh\nexec python3 "{script}" --staged\n')
    hook.chmod(0o755)
    print(f"installed {hook}")
    return 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--staged", action="store_true", help="check only what is staged for commit")
    ap.add_argument("--install-hook", action="store_true", help="install a git pre-commit hook that runs --staged")
    args = ap.parse_args(argv)
    if args.install_hook:
        return install_hook()
    secrets = known_secrets()
    if args.staged:
        paths = [p for p in git("diff", "--cached", "--name-only", "--diff-filter=ACMR").split("\n") if p]
        read = lambda p: read_blob(f":{p}")
    else:
        paths = [p for p in git("ls-files").split("\n") if p]
        read = lambda p: read_blob(f"HEAD:{p}") if subprocess.run(["git", "cat-file", "-e", f"HEAD:{p}"], capture_output=True).returncode == 0 else None
    problems = []
    for p in paths:
        problems += scan_file(p, read(p), secrets)
    if problems:
        print("Possible secrets found, nothing should be committed until these are fixed:", file=sys.stderr)
        for line in problems:
            print("  " + line, file=sys.stderr)
        return 1
    print(f"secret check passed ({len(paths)} files, {len(secrets)} known secret values compared)")
    return 0


if __name__ == "__main__":
    sys.exit(main())

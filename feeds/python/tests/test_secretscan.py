import importlib.util
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[2] / "scripts" / "check_no_secrets.py"
spec = importlib.util.spec_from_file_location("check_no_secrets", SCRIPT)
scan = importlib.util.module_from_spec(spec)
spec.loader.exec_module(scan)


class ScanFileTests(unittest.TestCase):
    def test_forbidden_file_types(self):
        for name in ("certs/client.p12", "a/b.pem", "x.key", "config.toml", ".env", "tak-client-accounts.txt"):
            self.assertTrue(scan.scan_file(name, "", {}), name)
        self.assertEqual(scan.scan_file("python/config.example.toml", "ok = 1", {}), [])

    def test_private_key_block(self):
        self.assertTrue(scan.scan_file("n.txt", "x\n-----BEGIN RSA PRIVATE KEY-----\n", {}))  # secretscan: allow
        self.assertTrue(scan.scan_file("n.txt", "-----BEGIN PRIVATE KEY-----", {}))  # secretscan: allow

    def test_hardcoded_assignments(self):
        bad = ['TOMTOM_API_KEY = "abcdef0123456789abcdef"', "password: 'Sup3rS3cretPassw0rd!'", 'AISSTREAM_API_KEY="0123456789abcdef0123"']  # secretscan: allow
        for line in bad:
            self.assertTrue(scan.scan_file("a.py", line, {}), line)
        good = ['TOMTOM_API_KEY=your-key-here', 'export FIRMS_MAP_KEY=...', 'TOMTOM_API_KEY = os.environ["X"]',
                'self.api_key = os.environ.get(self.key_env, "")', 'TAK_P12_PASSWORD=<password>', 'token = "short"',
                'KEY = "abcdef0123456789abcdef"  # secretscan: allow', '"cert_password": "PYTAK_TLS_CLIENT_PASSWORD",']
        for line in good:
            self.assertEqual(scan.scan_file("a.py", line, {}), [], line)

    def test_real_values_are_caught_without_printing_them(self):
        secret = "Zq9-real-looking-value"  # secretscan: allow
        problems = scan.scan_file("notes.md", f"my key is {secret} ok", {"MYSERVICE_API_KEY": secret})
        self.assertEqual(len(problems), 1)
        self.assertIn("$MYSERVICE_API_KEY", problems[0])
        self.assertNotIn(secret, problems[0])

    def test_published_default_password_is_not_a_secret_but_a_chosen_one_is(self):
        import os, tempfile
        from pathlib import Path as P
        with tempfile.TemporaryDirectory() as home:
            P(home, ".bashrc.keys").write_text("TAK_P12_PASSWORD=atakatak\nFIRMS_MAP_KEY=abcdef0123456789\nOTHER_PASSWORD=MyOwnPassw0rd\n")  # secretscan: allow
            old = os.environ.get("HOME")
            os.environ["HOME"] = home
            try:
                found = scan.known_secrets()
            finally:
                os.environ["HOME"] = old
        self.assertNotIn("TAK_P12_PASSWORD", found)
        self.assertIn("FIRMS_MAP_KEY", found)
        self.assertIn("OTHER_PASSWORD", found)

    def test_our_own_files_are_clean(self):
        root = SCRIPT.parents[1]
        tracked = [p for p in root.rglob("*") if p.is_file() and "__pycache__" not in p.parts
                   and not {"certs", "config", ".venv"} & set(p.parts) and p.name != "config.toml"]
        problems = [m for p in tracked if p.suffix in (".py", ".md", ".toml", ".yml", ".yaml", ".json")
                    for m in scan.scan_file(str(p.relative_to(root)), p.read_text(errors="replace"), {})]
        self.assertEqual(problems, [])


class StagedHookTests(unittest.TestCase):
    def test_staged_check_blocks_a_certificate(self):
        with tempfile.TemporaryDirectory() as d:
            run = lambda *a, **k: subprocess.run(a, cwd=d, capture_output=True, text=True, **k)
            run("git", "init", "-q")
            Path(d, "client.p12").write_bytes(b"\x30\x82binary")
            Path(d, "ok.txt").write_text("hello")
            run("git", "add", "ok.txt", "client.p12")
            res = run("python3", str(SCRIPT), "--staged", env={**os.environ, "HOME": d})
            self.assertEqual(res.returncode, 1)
            self.assertIn("client.p12", res.stderr)
            run("git", "reset", "-q", "client.p12")
            self.assertEqual(run("python3", str(SCRIPT), "--staged", env={**os.environ, "HOME": d}).returncode, 0)


if __name__ == "__main__":
    unittest.main()

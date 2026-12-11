import asyncio
import xml.etree.ElementTree as ET

import pytest

from tak_traffic_sim import cli
from tak_traffic_sim.sim import build_fleet, parse_mix


def cfg_for(argv, environ=None, tmp_path=None):
    args = cli.build_parser().parse_args(argv)
    return cli.load_config(args, environ=environ or {})


def test_defaults():
    cfg = cfg_for([])
    assert cfg["COT_URL"] == "tcp://127.0.0.1:8087"
    assert cfg["mix"] == "car:10"


def test_precedence(tmp_path):
    ini = tmp_path / "c.ini"
    ini.write_text(
        "[tak_traffic_sim]\nCOT_URL = tcp://file:1\nmix = truck:3\nradius = 500\n"
    )
    cfg = cfg_for(
        ["-c", str(ini), "--radius", "750"],
        environ={"COT_URL": "tcp://env:2", "UNRELATED": "x"},
    )
    assert cfg["COT_URL"] == "tcp://env:2"  # env beats file
    assert cfg["mix"] == "truck:3"  # file beats default
    assert cfg["radius"] == "750.0"  # CLI beats file
    assert "UNRELATED" not in cfg


def test_flags():
    cfg = cfg_for(["-u", "tls://h:8089", "--cert", "c.pem", "--key", "k.pem",
                   "--insecure", "-n", "4"])
    assert cfg["COT_URL"] == "tls://h:8089"
    assert cfg["PYTAK_TLS_CLIENT_CERT"] == "c.pem"
    assert cfg["PYTAK_TLS_CLIENT_KEY"] == "k.pem"
    assert cfg["PYTAK_TLS_DONT_VERIFY"] == "1"
    assert cfg["mix"] == "car:4"


def test_dry_run_overrides_url():
    assert cfg_for(["-u", "tcp://x:1", "--dry-run"])["COT_URL"] == "log://stdout"


def test_bad_mix_exits_2(capsys):
    assert cli.main(["--mix", "boat:2", "--dry-run"]) == 2
    assert "unknown vehicle type" in capsys.readouterr().err


def test_sends_to_tcp_server():
    """End to end: a fake TAK Server on localhost receives the fleet's CoT."""

    async def scenario():
        received = bytearray()
        clients = []

        async def handle(reader, writer):
            clients.append(writer)
            while chunk := await reader.read(65536):
                received.extend(chunk)

        server = await asyncio.start_server(handle, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        cfg = cfg_for(["-u", f"tcp://127.0.0.1:{port}", "-i", "0.5", "--mix", "car:3,helo:1"])
        cfg["PYTAK_NO_HELLO"] = "1"
        fleet = build_fleet(parse_mix(cfg["mix"]), 27.8, -82.7, 1000, "IT", seed=1)
        await cli.run(cfg, fleet, duration=1.8)
        await asyncio.sleep(0.2)
        server.close()
        for w in clients:
            w.close()
        await server.wait_closed()
        return bytes(received)

    data = asyncio.run(scenario())
    events = [ET.fromstring(b"<event" + part) for part in data.split(b"<event")[1:]]
    uids = {e.get("uid") for e in events}
    assert uids == {"IT-CAR-001", "IT-CAR-002", "IT-CAR-003", "IT-HELO-001"}
    # Several updates per vehicle, and positions change between them.
    car1 = [e for e in events if e.get("uid") == "IT-CAR-001"]
    assert len(car1) >= 3
    assert car1[0].find("point").get("lat") != car1[-1].find("point").get("lat")

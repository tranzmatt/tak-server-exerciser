import json
import socket
import threading

import pytest

from tak_traffic_sim.gps import parse_hostport, read_fix


@pytest.mark.parametrize("spec,expected", [
    (None, ("localhost", 2947)),
    ("", ("localhost", 2947)),
    ("takbox", ("takbox", 2947)),
    ("takbox:3000", ("takbox", 3000)),
    ("[::1]:2948", ("::1", 2948)),
])
def test_parse_hostport(spec, expected):
    assert parse_hostport(spec) == expected


def fake_gpsd(messages):
    srv = socket.socket()
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)

    def serve():
        conn, _ = srv.accept()
        with conn:
            conn.recv(1024)  # ?WATCH
            for m in messages:
                conn.sendall((json.dumps(m) + "\n").encode())
            conn.recv(1024)  # wait for client to hang up

    threading.Thread(target=serve, daemon=True).start()
    return srv.getsockname()[1]


def test_read_fix_skips_until_2d_fix():
    port = fake_gpsd([
        {"class": "VERSION", "release": "3.25"},
        {"class": "TPV", "mode": 1},
        {"class": "SKY", "satellites": []},
        {"class": "TPV", "mode": 3, "lat": 27.95, "lon": -82.46, "altHAE": 12.5},
    ])
    assert read_fix("127.0.0.1", port, timeout=5) == (27.95, -82.46, 12.5)


def test_read_fix_times_out_without_fix():
    port = fake_gpsd([{"class": "TPV", "mode": 1}])
    with pytest.raises(TimeoutError):
        read_fix("127.0.0.1", port, timeout=0.5)

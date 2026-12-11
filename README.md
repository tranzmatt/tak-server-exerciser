# TAK server exerciser

Send simulated Cursor on Target (CoT) position reports to a TAK server using
Python 3 (no third-party dependencies). Only use this against a server you are
authorized to exercise.

```sh
python3 tak_exerciser.py --host tak.example.com --port 8087 \
  --count 100 --clients 10 --interval 0.1 --lat 38.8977 --lon -77.0365
```

The program opens one connection and sends `--count` events, cycling through
`--clients` simulated entities. Positions are randomly generated near the
specified latitude and longitude; `--seed` makes positions reproducible.
Defaults are 10 events, 5 entities, one second between events, and a center of
0,0. Each run uses unique entity IDs. `--stale-seconds` controls event expiry.

For a TLS-enabled TAK streaming port, explicitly enable TLS and supply the
server's CA and, if required, a PEM client certificate and private key:

```sh
python3 tak_exerciser.py --host tak.example.com --port 8089 --tls \
  --ca-file ca.pem --cert-file client.pem --key-file client.key
```

TLS 1.2 or newer is required, and the server certificate and hostname are
verified. Without `--tls`, the
connection is unencrypted and provides no authentication. Server port
configuration varies; the default port is 8087 even when `--tls` is set.
Run `python3 tak_exerciser.py --help` for all options.
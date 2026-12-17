# tak-server-exerciser

Exercise a TAK Server and the clients connected to it (ATAK, WinTAK, iTAK, TAKX…)
by filling the map with live and simulated activity around a location, sent as
Cursor on Target (CoT) events.

## Start here

The repo holds three tools. Pick one; they do not depend on each other.

| You want | Use | Needs | Instructions |
|---|---|---|---|
| Live public data (aircraft, ships, weather alerts, traffic, quakes, fires) **on your TAKX map**, with a panel to control it | the **tak-feeds TAKX plugin** | TAKX-CIV 5.8.0 and a JDK to build it | [takx/README.md](takx/README.md) |
| The same live data **sent to a TAK Server** by a script or Docker container, so every client sees it | **tak-feeds** (Python) | Python 3.11+ or Docker, and a client certificate | [feeds/README.md](feeds/README.md) |
| **Simulated** vehicles, plus your own ADS-B receiver, TomTom traffic and transit, sent to a TAK Server | **tak-exerciser** (Python) | Python 3.9+ | [this page](#install-tak-exerciser) |

All three start from the same clone:

```bash
git clone https://github.com/tranzmatt/tak-server-exerciser.git
cd tak-server-exerciser
```

The rest of this page is about `tak-exerciser`.

The main command is `tak-exerciser`. It runs as a single service next to the
TAK Server, so every connected client sees the same data with nothing to
install on the clients. It combines:

| Source | What appears on the map | Needs |
|---|---|---|
| ADS-B | Aircraft near you | Your RTL-SDR decoder (readsb/dump1090) and/or adsb.lol (free, no key) |
| TomTom | Crashes, jams, closures and roadworks, as colored markers and lines along the road; removed when they clear | Free TomTom API key |
| Simulation | Cars, trucks, EMS and helicopters, optionally driving on real OpenStreetMap streets | Nothing |
| Transit | Live buses and trains from a GTFS-Realtime feed (Harford Transit LINK built in) | The agency's feed |

All of it is centered on a location that can be:
- **fixed:** `--lat`/`--lon`
- **from gpsd:** `--gpsd`
- **a TAK user:** `--follow CALLSIGN`, which follows that user as they move

When the location moves more than `--recenter` meters (1 km by default), the
area moves with it.

There are also two single-purpose commands: `tak-traffic-sim` (simulation only)
and `tak-transit` (transit only).

The connection uses [PyTAK](https://github.com/snstac/pytak): TCP, TLS with
client certificates or username/password enrollment, TAK data packages, and
automatic reconnects.

## Install tak-exerciser

Python 3.9 or later. From the repo folder (on Debian or Ubuntu, `sudo apt install python3-venv` first if `venv` fails):

```bash
python3 -m venv .venv && . .venv/bin/activate
pip install -e .
tak-traffic-sim --dry-run --mix car:2 --duration 5    # check: prints CoT, sends nothing
```

## tak-exerciser quick start

On the TAK Server box, with gpsd and an ADS-B decoder running there:

```bash
export TOMTOM_API_KEY=your-key
tak-exerciser -u tls+wo://localhost:8089 --username simuser --gpsd --adsb-local http://localhost:8080/data/aircraft.json --adsb-lol --tomtom -n 15 --roads --transit harford
```

That command:
- **Centers on the box's GPS position.** The area for aircraft, incidents and transit is `--radius` (20 km by default).
- **Aircraft:** reads them from your receiver every 5 seconds, plus adsb.lol every 15 seconds for coverage beyond your antenna.
- **Incidents:** polls TomTom every 5 minutes. Change that with `--tomtom-interval` to fit your free-tier quota.
- **Simulation:** drives 15 simulated cars on real streets within 3 km (`--sim-radius`).
- **Transit:** relays Harford Transit LINK buses that are inside the area.

Other ways to set the location:

```bash
# Fixed point
tak-exerciser --lat 39.5095 --lon -76.1641 --adsb-lol --tomtom -n 10 -u tcp://takserver:8087

# Follow a TAK user. The service watches the server for that callsign's
# position reports, and re-centers as they move.
tak-exerciser --follow "Bravo 1" --adsb-lol --tomtom -n 10 -u tls://takserver:8089 --username simuser
```

`--follow` needs to read from the server, so it ignores a `+wo` in the URL.
The service's own user must be able to see the followed user, so put them in the
same TAK Server group.

The decoder's JSON address depends on your setup. Common ones:
- readsb: `http://HOST:8080/data/aircraft.json`
- dump1090-fa or SkyAware: `http://HOST/skyaware/data/aircraft.json`
- tar1090: `http://HOST/tar1090/data/aircraft.json`

Run `tak-exerciser --help` for every option. Any option can also go in a config
file; see `config.example.ini`.

### What it sends

- **Aircraft:** UID `ICAO-<hex>`; callsign is the flight number or
  registration. Rotorcraft, UAVs and airport ground vehicles get their own CoT
  types. Remarks give altitude, speed and squawk, and lead with
  emergency squawks (7500/7600/7700).
- **Incidents:** a spot marker colored by type and severity:
  - red: crashes, major jams
  - orange: roadworks, lane closures, moderate jams
  - yellow: minor jams
  - black: closures
  - blue: weather

  Jams, closures and roadworks also get a line along the affected road.
  Remarks give the description, delay and length. When an incident clears, its
  marker and line are deleted.
- **Simulated units:** as described below.
- **Transit:** see `tak-transit` below.

## tak-traffic-sim quick start

Send 10 cars over plain TCP to a server on this machine (TAK Server's
unsecured CoT input defaults to port 8087):

```bash
tak-traffic-sim -u tcp://127.0.0.1:8087
```

Use a mix of unit types around a different location:

```bash
tak-traffic-sim -u tcp://tak.local:8087 --lat 38.8895 --lon -77.0353 --radius 5000 --mix car:15,truck:4,ems:2,helo:2
```

Print the CoT XML instead of sending it, to see what goes on the wire:

```bash
tak-traffic-sim --dry-run --mix car:2 --duration 5
```

Stop with Ctrl-C. Icons on the clients go stale, and then disappear, after
`--stale` seconds without updates (60 by default).

## Traffic on real streets around your GPS

Two options make the traffic local and believable:

- `--gpsd [HOST[:PORT]]` centers the simulation on the position reported by
  [gpsd](https://gpsd.io/). With no value it uses `localhost:2947`.
- `--roads` drives cars, trucks and EMS along real streets. The street network
  within `--radius` is downloaded once from OpenStreetMap's public Overpass API
  (free, no key) and cached in `~/.cache/tak-traffic-sim/`, so later runs at the
  same place need no internet. Vehicles keep to one-way streets, travel at
  typical speeds for each road type (or the posted `maxspeed`), and turn at
  intersections. Helicopters still fly freely.

On the TAK Server box, with gpsd running there:

```bash
tak-traffic-sim -u tls+wo://localhost:8089 --username simuser --gpsd --roads --mix car:20,truck:5,ems:2,helo:1
```

From another machine, point `--gpsd` at the server: `--gpsd takserver.lan`.
gpsd only listens on localhost by default. To allow network clients, start
it with `-G` (Debian/Ubuntu: add `-G` to `GPSD_OPTIONS` in `/etc/default/gpsd`)
and make sure its socket listens on all addresses.

Above 8 km radius only major roads are downloaded, to keep the download small.
If the download fails, the simulator warns and falls back to free movement.
For machines with no internet access, save the street network on a machine that
has it, using the same query, and pass it with `--roads-file roads.json`.

## Live transit vehicles (`tak-transit`)

Many transit agencies publish the live positions of their buses and trains in
the GTFS-Realtime format. `tak-transit` polls such a feed and sends each vehicle
to the TAK Server, with callsigns like `LINK 1 #1203` (agency, route, vehicle).

Harford Transit LINK (Aberdeen, Bel Air and Havre de Grace, MD) is built in
and needs no key:

```bash
tak-transit -a harford -u tls+wo://localhost:8089 --username simuser
```

Any other agency's vehicle-positions feed works with `--feed`. Add `--static`
pointing at the agency's GTFS schedule `.zip` for route names, and `--name` for
the callsign prefix:

```bash
tak-transit --feed https://example.org/gtfs-rt/vehiclePositions --static https://example.org/gtfs.zip --name HART
```

[Transitland](https://www.transit.land/) and the
[Mobility Database](https://mobilitydatabase.org/) list feeds by area. Some
agencies' feeds need a key, often through a vendor such as Swiftly.

Useful options:

- `--radius 10000 --gpsd`: only send vehicles within 10 km of the gpsd
  position (or use `--lat`/`--lon`).
- `-i`: seconds between polls (15 by default).
- `--max-age`: skip vehicles that haven't reported for this many seconds
  (600 by default).
- `--stale`: seconds before an icon goes stale on the clients (120 by default).

The connection options (`-u`, `--username`, `--cert`, `-p`, `--insecure`,
`--dry-run`…) are the same as for `tak-traffic-sim`. Run it next to the
simulator to get real buses and simulated traffic together.

## Connecting over TLS (port 8089)

Most TAK Servers require mutual TLS: the simulator needs a client certificate
the server trusts. There are three ways to get one.

### 1. Username and password (certificate enrollment)

If your clients sign in with a username and password, the simulator can do
the same. It requests a client certificate from the server's enrollment API on
port 8446, caches it under `~/.pytak/certs/`, and then connects on 8089:

```bash
tak-traffic-sim -u tls+wo://192.168.1.50:8089 --username simuser
```

It prompts for the password. You can also pass `--password`, or set
`TAK_USERNAME` and `TAK_PASSWORD` in the environment. Later runs reuse the
cached certificate while it is valid.

During enrollment the server's certificate is not checked, which suits a LAN
server with a self-signed or private CA. To check it, pass the server's CA
chain with `--cafile` (see "Intermediate CAs" below).

### 2. A data package

Give it the same data package (`.zip`) you import into WinTAK. The package
supplies the server address and certificates:

```bash
tak-traffic-sim -p MyServer.zip
```

### 3. Certificate files

```bash
tak-traffic-sim -u tls+wo://tak.example.com:8089 --cert client.pem --key client.key --cafile ca-chain.pem
```

A `.p12` client certificate also works: `--cert user.p12 --cert-password atakatak`.

### Intermediate CAs

When the server certificate is signed by an intermediate CA, `--cafile` must
hold the whole chain, intermediate and root, in one PEM file:

```bash
cat intermediate-ca.pem root-ca.pem > ca-chain.pem
```

If you only have the TAK truststore `.p12` (password usually `atakatak`), take
the chain out of it:

```bash
openssl pkcs12 -in truststore-intermediate.p12 -nokeys -out ca-chain.pem
```

Server certificates whose name doesn't match the address you connect to (for
example, connecting by IP address) will still fail the check. In that case,
`--insecure` skips certificate and hostname checks entirely.

### Notes

The `+wo` (write-only) suffix tells PyTAK not to read what the server sends
back, which the simulator doesn't need.

## Options

| Flag | Default | Meaning |
|---|---|---|
| `-u`, `--url` | `tcp://127.0.0.1:8087` | CoT destination: `tcp://`, `tls://`, `udp://`, `log://stdout`… |
| `-p`, `--package` | | TAK data package that sets URL and certificates |
| `--cert`, `--key`, `--cafile` | | Client certificate, key, and CA (PEM) |
| `--cert-password` | | Password for the certificate or key |
| `--username`, `--password` | | Enroll for a client certificate with a TAK user (port 8446) |
| `--insecure` | off | Don't verify the server certificate or hostname |
| `--dry-run` | off | Print CoT to stdout instead of connecting |
| `--gpsd [HOST[:PORT]]` | | Center on the gpsd position (default `localhost:2947`) |
| `--roads` | off | Drive ground units on real OpenStreetMap streets |
| `--roads-file` | | Use a saved Overpass JSON street network (implies `--roads`) |
| `--lat`, `--lon` | 27.8428, -82.6995 | Center of the operating area |
| `--radius` | 3000 | Operating radius in meters; units turn back at the edge |
| `-m`, `--mix` | `car:10` | Units to simulate, e.g. `car:8,truck:2,ems:1,helo:1` |
| `-n`, `--count` | | Shortcut for `--mix car:N` |
| `-i`, `--interval` | 2.0 | Seconds between position updates |
| `--stale` | 60 | Seconds before an icon goes stale on the clients |
| `--uid-prefix` | `TRAFFIC-SIM` | UID prefix; use different prefixes to run several simulators at once |
| `--seed` | | Random seed for a repeatable run |
| `--duration` | | Stop after this many seconds |
| `-c`, `--config` | | INI file (see below) |
| `-v`, `--verbose` | off | Debug logging |

### Unit types

| Name | CoT type | Callsigns | Speed (m/s) | Altitude (m) |
|---|---|---|---|---|
| `car` | `a-n-G-E-V-C` (neutral civilian vehicle) | CAR-01… | 5–32 | 10 |
| `truck` | `a-n-G-E-V-C` | TRUCK-01… | 4–25 | 10 |
| `ems` | `a-f-G-E-V-C` (friendly civilian vehicle) | EMS-01… | 10–40 | 10 |
| `helo` | `a-n-A-C-H` (neutral civilian rotary wing) | HELO-01… | 30–65 | 300 |

## Config file and environment variables

Copy `config.example.ini` to `config.ini`, edit it, and run
`tak-traffic-sim -c config.ini`. Any PyTAK setting can go in the
`[tak_traffic_sim]` section, such as `PYTAK_TLS_CLIENT_CERT` or `PYTAK_NO_HELLO`.
The usual PyTAK environment variables (`COT_URL`, `PREF_PACKAGE`,
`PYTAK_TLS_*`) work too.

Settings are applied in this order, with later ones winning: built-in defaults,
the config file, environment variables, then command-line flags.

## Load testing

To put more load on the server, raise the unit count and shorten the interval:
`-n 500 -i 1` sends about 500 events a second. You can also run several copies
at once with different `--uid-prefix` values, so their units don't overwrite
each other.

## Real traffic instead of simulated

PyTAK has companion gateways that send live data to the same server:
[adsbcot](https://github.com/snstac/adsbcot) for aircraft and
[aiscot](https://github.com/snstac/aiscot) for ships.

## Development

```bash
pip install -e '.[test]'
pytest
```

The tests cover the movement model and CoT output, and an end-to-end test sends
traffic to a fake TCP TAK Server on localhost. GitHub Actions runs them on every
push.

# tak-feeds

Fill a TAK map with **live public data** so you can exercise a TAK Server and every client
connected to it (ATAK, WinTAK, iTAK, TAKX): aircraft, ships, weather alerts, traffic incidents,
earthquakes, fire hotspots and natural events, all sent as Cursor on Target (CoT) over TLS.

It is a single self-contained Python program (standard library only), with a Docker image, that
**checks what it can do before it starts**: it finds your API keys, skips feeds that lack one,
and can follow a GPS through gpsd, or use a fixed location when there is no GPS, so the data always
surrounds you.

## How it works

```
 public data sources            tak-feeds                       your TAK Server       clients
 adsb.lol, aisstream.io,   -->  polls each feed around     -->  8089 (TLS, client  --> ATAK, WinTAK,
 NWS, TomTom, USGS,             your position, converts         certificate) or       iTAK, TAKX
 NASA FIRMS and EONET           to CoT, paces the sends         8087 (plain TCP)
                                       ^
                       position: gpsd, else a fixed [location]
```

- The **position** is a circle (centre, radius) around where you are. It comes from gpsd when a
  GPS has a fix, otherwise from a fixed `[location]`; extra `[[area]]` circles are always added.
- Each **feed** polls its public source on its own schedule and turns the results into Cursor on Target
  events. Items have stable IDs, so a moving aircraft or ship updates in place instead of piling up,
  and each has a stale time so old items clear themselves from the map.
- It connects to the server **as a normal client** using a client certificate, so everything it sends
  goes to the group that certificate is registered in.

## What appears on the map

| Feed | Source | Key | On the map |
|---|---|---|---|
| `adsb` | [adsb.lol](https://adsb.lol) | none | aircraft with callsign, altitude, course, speed |
| `ais` | [aisstream.io](https://aisstream.io) (live stream) | `AISSTREAM_API_KEY` | ships with name, type, speed, destination |
| `nws` | [National Weather Service](https://www.weather.gov/documentation/services-web-api) alerts (US) | none | zone polygons coloured by severity, plus a marker per alert |
| `nws_obs` | NWS observations (US) | none | temperature, wind, pressure at nearby airports and stations |
| `traffic` | [TomTom](https://developer.tomtom.com) incidents | `TOMTOM_API_KEY` | crashes, closures, jams, roadworks; colour and a text tag (`[JAM]`, `[CLOSED]`...) by category |
| `usgs` | [USGS](https://earthquake.usgs.gov/earthquakes/feed/) | none | recent earthquakes |
| `firms` | [NASA FIRMS](https://firms.modaps.eosdis.nasa.gov/api/) | `FIRMS_MAP_KEY` | satellite fire hotspots, strongest first |
| `eonet` | [NASA EONET](https://eonet.gsfc.nasa.gov) | none | wildfires, storms, volcanoes, floods |

All keys are free. Coverage is anywhere in the world except `nws`/`nws_obs` (US only). Details
of the CoT each feed produces (types, UIDs, timing) are in [docs/feeds.md](docs/feeds.md).

## Quick start (Python)

You need `git`, Python 3.11 or later and, for `.p12` client certificates, the `openssl` command. On Debian or
Ubuntu: `sudo apt install git python3-venv openssl`.

**1. Install it and see the data.** No server, certificate or key is needed for this:

```bash
git clone https://github.com/tranzmatt/tak-server-exerciser.git
cd tak-server-exerciser/feeds/python
python3 -m venv .venv && . .venv/bin/activate
pip install -e .

cp config.example.toml config.toml              # then set [location] to where you are
tak-feeds run -c config.toml --dry-run --once   # print the CoT instead of sending it
```

**2. Connect it to your TAK Server.** Get a client certificate ([docs/certificates.md](docs/certificates.md)),
put it and the server's CA in `feeds/python/certs/`, and set `[server]` in `config.toml`:

```bash
export TAK_P12_PASSWORD='...'              # the certificate's password
tak-feeds doctor -c config.toml --probe    # check everything, send nothing
tak-feeds run -c config.toml               # send to the server (Ctrl-C to stop)
```

Until `[server]` is filled in, `doctor` reports the example address as `UNREACHABLE`. In a new terminal, run
`. .venv/bin/activate` again before using `tak-feeds`.

## Quick start (Docker)

You need `git`, Docker with Compose, and a client certificate ([docs/certificates.md](docs/certificates.md)).

```bash
git clone https://github.com/tranzmatt/tak-server-exerciser.git
cd tak-server-exerciser/feeds
mkdir -p config/certs
cp docker/config.example.toml config/config.toml       # edit it
cp client.p12 root-ca.pem config/certs/                # your certificate and CA, under these names

export PUID=$(id -u) PGID=$(id -g)      # lets the container read your 0600 certificate
export TAK_P12_PASSWORD='...'           # certificate password
export KEYS_FILE=~/.bashrc.keys         # optional: file with TOMTOM_API_KEY=... etc.

docker compose run --rm tak-feeds doctor -c /config/config.toml --probe
docker compose up -d                    # start
docker compose logs -f                  # watch
docker compose down                     # stop
```

The image is small (about 140 MB), runs as an unprivileged user with a read-only filesystem and
no capabilities, and shuts down cleanly on `docker stop`.

No GPS or gpsd? Add `TAK_LAT=... TAK_LON=...` to the `docker compose` command, or uncomment `[location]`
in `config/config.toml` (see [No GPS?](#no-gps-set-a-fixed-location)).

### Following a GPS (gpsd) from the container

Set `[gpsd]` in the config to wherever gpsd runs:

| gpsd runs on | `[gpsd] host` | Also needed |
|---|---|---|
| another machine (for example the TAK Server) | its address | nothing; gpsd must listen on the network (`gpsd -G`) |
| the Docker host, listening on the network (`-G`) | `host.docker.internal` | nothing (compose maps it) |
| the Docker host, **localhost only** (the default) | `127.0.0.1` | `docker compose -f docker-compose.yml -f docker-compose.hostnet.yml up -d` |

gpsd has no authentication, so keep it on a trusted network. A USB GPS plugged into the Docker
host should be served by gpsd on the host; this image does not run gpsd itself.

## No GPS? Set a fixed location

gpsd is optional, and often unavailable (indoors, a lab, a VM). Give `tak-feeds` a fixed position
and it uses it whenever there is no GPS fix. It also works with no gpsd at all.

```toml
[location]
lat = 27.9506
lon = -82.4572
radius_km = 60
```

or without editing any file:

```bash
tak-feeds run -c config.toml --lat 27.9506 --lon -82.4572 --radius-km 60
TAK_LAT=27.9506 TAK_LON=-82.4572 docker compose up -d        # Docker
```

If `[gpsd]` is on as well, the live GPS wins while it has a fix, the fixed location takes over when the
fix is lost (the log says `position source: fixed location`), and the GPS takes over again when it
returns. Precedence: command line, then `TAK_LAT`/`TAK_LON`/`TAK_RADIUS_KM`, then `[location]`. The
presence marker for the exerciser itself sits at the same position. `[[area]]` blocks still work
for covering several fixed places at once.

## Smart startup: keys and `doctor`

Before sending anything, the program works out what can run:

- **Keys** come from the environment first, then from an optional keys file
  (`[keys] file = "~/.bashrc.keys"` or `--keys-file`). The file is parsed, never executed: only
  `NAME=value` / `export NAME=value` lines for the names it needs are read, and lines using shell
  expansion are ignored. Keep it `chmod 600`.
- A feed with no key is **skipped with a reason** and the others keep running (`--strict` makes
  it an error instead). Keys never appear in logs or error messages.
- `tak-feeds doctor` reports keys found, the server's TLS handshake and whether it accepted your
  client certificate, the gpsd fix, the active areas, and which feeds are ready. `--probe` polls
  each ready feed once.

| Variable | Used by | Get it |
|---|---|---|
| `TOMTOM_API_KEY` | `traffic` | developer.tomtom.com |
| `FIRMS_MAP_KEY` | `firms` | firms.modaps.eosdis.nasa.gov/api/map_key |
| `AISSTREAM_API_KEY` | `ais` | aisstream.io |
| `TAK_P12_PASSWORD` | client certificate | the password you set (can also be in the keys file) |

## Command reference

| Command | What it does |
|---|---|
| `tak-feeds doctor -c config.toml [--probe]` | Checks keys, the server's TLS handshake and client certificate, gpsd and the position in use, and which feeds are ready. `--probe` also polls each ready feed once. Sends nothing. |
| `tak-feeds run -c config.toml` | Polls the feeds and sends CoT until stopped (Ctrl-C or `docker stop`). |
| `tak-feeds feeds` | Lists the feeds with their default intervals and what each needs. |
| `tak-feeds check-config -c config.toml` | Validates a config file and shows the position and feeds it selects. |

Useful options for `run`: `--dry-run` (print the CoT instead of sending), `--once` (poll every feed once
and exit), `--duration SECONDS`, `--feeds adsb,eonet` (run only these), `--strict` (fail if a feed lacks
its key), `--keys-file PATH`, and `--lat/--lon/--radius-km`. `-v` before the command turns on debug
logging. In Docker, put the same words after the service name:
`docker compose run --rm tak-feeds run -c /config/config.toml --dry-run --once`.

## Configuration

[`python/config.example.toml`](python/config.example.toml) documents every option. In short:

- `[server]`: host, port, `tls`/`tcp`, client certificate (`.p12` or PEM), CA, verification level.
- `[location]`: a fixed position used when there is no GPS fix. `[gpsd]`: follow a GPS. `[[area]]`: extra
  fixed circles that are always populated. You need at least one of the three.
- `[feeds.<name>]`: per-feed `enabled`, `interval`, `max_entities` and feed-specific options
  (for example `skip_categories` and `label_style` for traffic, `min_confidence` for FIRMS).
  Leave out `[feeds]` entirely to run every feed that has what it needs.
- `[run] send_rate` caps events per second. `[identity]` sets the exerciser's own callsign, UID and marker.

Per-feed options (all optional; `interval` and `max_entities` apply to every feed):

| Feed | Options |
|---|---|
| `adsb` | none (uses the area radius) |
| `usgs` | `feed` (e.g. `2.5_day`, `significant_day`, `all_hour`), `filter_to_areas` |
| `nws` | `shapes` (false = markers only), `max_shapes_per_alert`, `max_shape_points` |
| `nws_obs` | `max_stations`, `max_age_hours` |
| `eonet` | none |
| `traffic` | `radius_km` (keep at 45 or less for one request per poll), `skip_categories` (e.g. `[7, 9]` hides lane closures and roadworks), `min_magnitude` (0 to 4), `label_style` (`text`, `emoji`, `none`) |
| `firms` | `sources`, `day_range` (1 to 5), `min_confidence` (`low`, `nominal`, `high`) |
| `ais` | `radius_km`, `min_update_seconds`, `connect_timeout` |

### Connecting to your TAK Server

The server needs a streaming input that accepts your client certificate (the usual 8089 TLS
input). **[docs/certificates.md](docs/certificates.md) walks through creating a dedicated,
non-admin `exerciser` certificate** (`makeCert.sh client exerciser`, then register it with
`UserManager`), which also works for a fresh test server. Do not reuse the admin certificate.
Plain TCP on 8087 works for lab servers (`protocol = "tcp"`).

`tls_verify = "ca"` checks the server's certificate chain but not its hostname, which suits typical
self-signed TAK deployments; use `"full"` if your certificate names match.

## Troubleshooting

Start with `tak-feeds doctor -c config.toml --probe`; it names the problem in most cases.

| Symptom | What to check |
|---|---|
| `Server: ... FAILED` | Wrong host/port, the server's TLS input is not on 8089, a firewall, or the certificate is not trusted. See the table in [docs/certificates.md](docs/certificates.md). |
| Connected, but nothing on the map | The certificate's group differs from your client's group, or the client map is not near your position. Run with `-v` and look for `sent=` counts in the stats lines. |
| `feed traffic  skipped (TOMTOM_API_KEY not found)` | The key is not in the environment or the keys file. `doctor` shows, for each key, which of the two it came from. |
| `gpsd ... NO FIX` | gpsd is not reachable or has no satellites. Set a fixed `[location]` as a fallback. gpsd must listen on the network (`-G`) for another machine or a container. |
| Markers are white dots | The client ignores marker colours. The text tags (`[JAM]`, `[CLOSED]`) still say what they are; for other feeds, the callsign carries the information. |
| Few or no weather alerts | `nws` and `nws_obs` only cover the US, and only active alerts appear. |
| `firms: 0 events` | Often normal: no recent satellite fire detections nearby. |
| `poll_errors` rising in the stats | The public service is rate-limiting or down; the feed retries on its next interval. |
| Duplicate or stuck old markers | Markers expire by their stale time. Restarting with a different `[identity] uid` does not clear them; wait for expiry. |

## Be a good API citizen

These are free public services. The defaults poll gently (aircraft 15 s, weather and quakes
5 min, traffic 5 min, fires 30 min). The free TomTom tier allows about 2,500 requests a day; the
default (40 km, every 5 min) uses about 290. Please do not run many instances from one address.

## Development

```bash
cd python
PYTHONPATH=src python3 -m unittest discover -s tests     # or: pip install -e .[dev] && pytest
```

The tests cover the feeds against saved samples, real TLS handshakes with client certificates, a
fake WebSocket server for AIS, key-file parsing, and the preflight planner. To add a feed, subclass
`Feed` (or `StreamFeed` for a live connection) in `python/src/tak_feeds/feeds/`, register it in
`feeds/__init__.py`, add a fixture and a test, and document it in `docs/feeds.md`.

## Layout

```
README.md  LICENSE  Dockerfile  docker-compose.yml  docker-compose.hostnet.yml
docker/    config.example.toml for the container
docs/      feeds.md: the CoT contract every implementation follows
           certificates.md: creating a client certificate on a TAK Server
python/    the program: pyproject.toml, src/tak_feeds/, tests/, config.example.toml
scripts/   check_no_secrets.py: pre-commit and CI guard against committing keys or certificates
../.github/workflows/feeds.yml   CI: tests (Python 3.11-3.13), secret check, Docker build
```

## Roadmap

The TAKX (desktop) plugin in [takx/](../takx/README.md) follows the contract in
[docs/feeds.md](docs/feeds.md). No Android (ATAK) plugin is planned for now: ATAK connected to the TAK
Server already shows these feeds. Other feeds and ideas are listed at the end of that file.

## Security: keeping keys and certificates out of git

Never commit certificates, API keys or your `config.toml`. Three layers help:

1. `.gitignore` excludes `*.p12`, `*.pem`, `*.key`, `config.toml`, the Docker `config/` folder and more.
2. A guard script refuses a commit that contains a certificate, a private key, a credentials file, or
   the *actual value* of any key found in your environment or `~/.bashrc.keys`. Install it once per
   clone: `python3 feeds/scripts/check_no_secrets.py --install-hook`
3. CI runs the same check on every pull request.

The program itself only reads keys from the environment or a keys file, redacts them from all
output, and never executes the keys file.

## License

[MIT](LICENSE): free to use, copy and share, with no warranty.

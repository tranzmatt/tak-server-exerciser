# Feed and CoT contract

Every implementation (Python, Android, TAKX) should produce equivalent events so the same map
looks the same whichever tool is running.

## UIDs

`exerciser-<feed>-<source id>`, stable across polls so a track moves instead of duplicating.

| Feed | Source id |
|---|---|
| adsb | ICAO hex, lower-case |
| usgs | USGS event id |
| nws | first 16 hex chars of SHA-1 of the alert id; zone shapes add `-s0`, `-s1`... |
| nws_obs | station id (`exerciser-obs-KTPA`) |
| eonet | EONET event id |
| traffic | TomTom incident id |
| firms | `<lat>_<lon>_<acq date>_<acq time>_<satellite>` |
| ais | MMSI |

The exerciser's own presence marker uses the configured `identity.uid` (default `tak-exerciser-1`).

## CoT types and `how`

| Feed | type | how | Notes |
|---|---|---|---|
| adsb | `a-n-A-C-F` (rotorcraft, category A7: `a-n-A-C-H`) | `m-g` | hae from geometric altitude, else barometric; `track` = course and ground speed (m/s) |
| usgs | `b-m-p-s-m` | `h-e` | callsign `M<mag> quake`; hae = -depth |
| nws | `b-m-p-s-m` marker + `u-d-f` shapes | `h-e` | marker at the nearest affected zone; up to 6 zone polygons per alert (vertices as `<link point="lat,lon"/>`, `strokeColor`/`fillColor` by severity: Extreme red, Severe orange, Moderate yellow, else blue). Alerts are found by querying the area centre plus 6 points at 60% of the radius. Zone polygons are fetched once and cached; fragments under ~2 km are skipped |
| nws_obs | `b-m-p-s-m` | `h-e` | callsign like `KTPA 75°F S 11kt`; remarks carry sky, pressure, humidity, visibility; stations within the area radius, nearest first (max 15); observations older than 3 h are skipped |
| eonet | `b-m-p-s-m` | `h-e` | latest geometry; polygon centroid |
| traffic | `b-m-p-s-m` | `h-e` | callsign like `[JAM] I-275 +7min` or `[CLOSED] Court St – Franklin St` (tags: CRASH, JAM, CLOSED, LANE, WORKS, BROKEN, FOG, RAIN, ICE, WIND, FLOOD, HAZARD, ALERT; `label_style = "emoji"` or `"none"` for other styles); marker at the middle vertex of the affected road; opposite-direction duplicates merged (smallest id kept); stale = min(15 min, incident end) |
| firms | `b-m-p-s-m` | `m-g` | callsign `Fire hotspot <FRP> MW`; VIIRS (SNPP, NOAA-20) detections, low confidence dropped by default, strongest first, 1-day window; stale 3 h |
| ais | `a-n-S-C-M` (merchant: AIS types 60-89), else `a-n-S-X` | `m-g` | streaming (not polled); callsign = ship name or MMSI; `track` from SOG/COG; static data (type, destination, size) merged into later positions; at most one update per ship per 15 s; stale 15 min |
| presence | `a-f-G-U-C` | `m-g` | the exerciser itself, at the current position (see Position): the live gpsd fix (with course and speed), else the fixed `[location]`, else the first `[[area]]` |

## Position and areas

Every feed is asked for data inside a list of circular **areas** (centre, radius in km). The list is
rebuilt before each poll, in this order:

1. every configured `[[area]]` (always included);
2. the current position, from the first source that has one:
   1. **gpsd**, if enabled and it has a fix no older than `max_age` (60 s): an area named `gpsd`
      with `[gpsd] radius_km` (default 150);
   2. else the fixed **`[location]`** (`lat`, `lon`, `radius_km` default 150), which can also come from
      `--lat/--lon/--radius-km` or `TAK_LAT/TAK_LON/TAK_RADIUS_KM`;
   3. else nothing: feeds wait ("waiting for a gpsd fix") until a fix arrives.

The source is re-evaluated continuously, so a GPS that drops out falls back to the fixed location and
returns to GPS when the fix comes back; each change is logged. Streaming feeds (AIS) resubscribe when
the area moves. A plugin implementation should take the position from the client's own location
instead, with the same fixed-location fallback.

## Marker colours

Spot markers (`b-m-p-s-m`) carry `<color argb>` and a spot-map `<usericon>` of the same colour so ATAK
draws them coloured, not white. Shapes (`u-d-f`) use `strokeColor`/`fillColor`.

| Feed | Colour rule |
|---|---|
| traffic | by TomTom category: crash magenta, fog/ice/wind cyan, hazard orange, rain/flood blue, closed red, lane closed orange, roadworks yellow, broken vehicle purple. **Jam by delay: major red, moderate orange, minor amber** |
| nws | by severity: Extreme red, Severe orange, Moderate yellow, other blue (shape outline solid, fill about 20% opaque) |
| nws_obs | green |
| usgs | magnitude 5 or more magenta, otherwise purple |
| firms | FRP 50 MW or more red, otherwise orange |
| eonet | by category: wildfires orange, storms cyan, volcanoes red, floods blue, landslides and dust brown, drought yellow, others purple/orange |
| adsb, ais | the standard affiliation icons for their CoT type (no colour override) |

## Timing

| Feed | Poll interval | Stale |
|---|---|---|
| adsb | 15 s | 60 s |
| usgs | 300 s | 3600 s |
| nws | 300 s | until the alert's `expires` (min 60 s, max 24 h) |
| nws_obs | 600 s | 1 h |
| eonet | 900 s | 6 h |
| traffic | 300 s | 15 min (or the incident's end time) |
| firms | 1800 s | 3 h |
| ais | live stream | 15 min |

## Keys

`firms` needs `FIRMS_MAP_KEY` and `ais` needs `AISSTREAM_API_KEY`. Feeds without their key are skipped, not fatal; see the README's "Smart startup" section.

`traffic` needs `TOMTOM_API_KEY` (free tier ~2,500 requests/day; default radius 40 km = one request per poll, about 290/day). Larger radii are tiled into 90 km boxes (the API limits box size), multiplying requests.

## Wire format

Bare `<event>` XML elements written back to back on the streaming connection, with no XML
declaration. TLS 1.2+ with a client certificate (8089), or plain TCP (8087).
Protobuf (TAK Protocol v1) is not used yet.

## Adding a feed

A feed returns a list of CoT events for the given areas; it should be stateless apart from caches, use the UID scheme above so tracks update in place, and set a `stale` time so stale items disappear on their own.

Python: subclass `Feed` in `python/src/tak_feeds/feeds/`, implement `fetch(areas)`, register
it in `feeds/__init__.py`, add a fixture and a test. Document it here.

## Ideas not yet built

OpenSky aircraft, NOAA buoys and tides,
GTFS-realtime transit vehicles, OSM points of interest (Overpass), a simulated multi-user swarm
for load testing, TAK Protocol v1 protobuf output, CoT group/chat/geofence traffic.

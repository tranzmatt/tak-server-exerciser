# TAKX plugin for tak-feeds: design

Status: draft v2 for approval. Nothing has been built.

## Intent

`tak-feeds` (the Python tool in `feeds/`) fills a TAK Server and its clients with live public data. This
plugin does the same from **inside a TAKX desktop client**, so a tester can start and stop it from a
panel in the TAKX they already have open, with no separate program, certificate or config file.

The test case that drives the design: **one client pushes, another reads.** The pushing TAKX shows the
data on its own map directly (not echoed back from the server), the server relays it, and a second
client (the Windows instance) sees it arrive, as it did with the Python tool.

## Goals

- A docked panel in TAKX with Start/Stop, a switch for each output, a switch and status line for each
  feed (state, events sent, last error), and the position and radius in use.
- Produce **the same CoT as the Python tool** (UIDs, types, colours, stale times; spec in
  `feeds/docs/feeds.md`), so the two tools can run side by side and overwrite each other's markers.
- Two independent outputs, both on by default: **Show on my map** (local) and **Send to server**.
- **Position you control**, from the panel: the client's own location, a gpsd server you choose, a fixed
  position you type, or a spot you **click on the map**. The map click can be repeated any time you move.
- **API keys and tokens** inherited from the environment, with an override you can fill in yourself.
- **Runs on TAKX 5.8.0 (Java 17) now and 5.9.0 (Java 25) when released**, from the same source.
- All eight feeds eventually: adsb, ais, nws, nws_obs, traffic, usgs, firms, eonet.

## Non-goals

- Not an ATAK plugin (the next project; it reuses the contract, not this code).
- Not a replacement for the Python tool: headless, Docker and gpsd-as-a-service stay with Python.
- No new data sources beyond the eight; no CoT editing UI; no mission or chat traffic.
- Not published through any plugin store or signed; a local jar for testing.

## Anti-goals (a failure even if it technically works)

- Flooding the user's map or the server faster than a person can follow (the rate limit applies).
- Storing or logging API keys in the clear where a screenshot, log or the project file would expose them.
- Leaving markers that never expire (every event has a stale time).
- Stalling the TAKX UI: no network or parsing work on the UI thread.
- Moving the user's *own* position. The picked spot sets where data is fetched, never where the user's
  self marker is.

## Constraints

- **Two platform versions.** Target now: TAKX-CIV 5.8.0, Java 17 (`platform-5.8.0.jar`, installed at
  `/opt/TAKX-CIV`). Coming: 5.9.0, built against Java 25; the source tree at `Git/takx` is
  5.9.0-SNAPSHOT. This machine has JDKs 8, 17 and 21 but **no 25**, so Java 25 can only be checked once
  5.9.0 is installed somewhere.
- The official Gradle build needs TAK.gov Artifactory credentials; the plugin is compiled with `javac`
  against the installed jars instead (see Build).
- Plugins are CDI beans marked `@AppPlugin` that extend `AAppPlugin` and receive services through
  constructor injection (seen in the installed `plugin.cotinspector` jar).
- A TAKX started from a desktop menu does **not** see variables exported in `~/.bashrc`; so "inherit
  from the environment" alone would often find nothing. See API keys.

## Approaches considered

| | Approach | Trade-off |
|---|---|---|
| **A (chosen)** | Reimplement the feeds in Java inside the plugin | Most work, but one jar, no dependencies, works wherever TAKX runs, and uses the client's position, connection and map |
| B | Thin panel that launches the Python tool | Needs Python, a certificate and a config on every machine; cannot use the client's connection, position or map; "show on my own map" would round-trip through the server |
| C | Plugin talks to a separately running tak-feeds service | A deployment step and a protocol for nothing the panel needs |

## Design

### Structure: a TAKX-free core and a thin adapter

```
takx/
  core/     no TAKX imports. Feeds, CoT XML builder, key resolver, gpsd client, position logic, pacing.
            Plain Java 17 bytecode; unit-tested on its own, no TAKX needed.
  plugin/   the adapter: @AppPlugin class, Swing panel, map-click tool, and four small bridges
            (position, local sink, server sink, persistence). The only code that touches TAKX.
  build.sh  compile + package; takes the path of a platform jar set (5.8.0 now, 5.9.0 later)
  check-api.sh  verifies every TAKX method the adapter calls exists in a given platform jar
```

This is how the two versions are handled:

- **One jar for both.** Compiled with `--release 17`, the bytecode runs unchanged on the Java 17 of
  5.8.0 and the Java 25 of 5.9.0. Nothing in the core needs a newer Java.
- **The plugin touches few TAKX APIs**: `@AppPlugin`/`AAppPlugin`, `ICommonCommoManager` (send),
  `ICotEventReceiver` (local map), `ILocationProviderManager` (client position), `IUISpaceManager`
  (panel) and `IGlobeDelegate.getWorldWindow()` (map click). Comparing method names, the first three
  are identical in the 5.8.0 jar and the 5.9.0 source and the location and UI managers only gain methods.
  (`IGlobeDelegate.getMapRenderer` goes away in the source; we do not use it.) This is a name-level
  comparison, not a full signature check.
- **Guard**: `check-api.sh` lists the adapter's TAKX calls and fails if any is missing in the jar it is
  pointed at, so a 5.9.0 break shows up as one clear error at build time. It runs against 5.8.0 in CI
  and against 5.9.0 the day it exists.
- If 5.9.0 does change something the adapter uses, only the adapter changes (one bridge, one file);
  the feeds do not. If that ever forks the adapter, there would be one adapter per TAKX version over the
  same core.
- The plugin declares the lowest platform version it supports (`minimumSupportedVersion`) so TAKX
  refuses to load it on something older rather than failing oddly.

### Data flow

```
panel (Swing, docked right)        controller                          outputs
 start/stop, switches,   <------>  scheduler: one task per feed   -->  LocalSink  -> ICotEventReceiver
 position, keys, feeds             position source                      ServerSink -> broadcastCoT
                                   key resolver
                                   paced event queue
                                         |
                                   feeds: adsb, usgs, nws, nws_obs, eonet, traffic, firms, ais
```

- **LocalSink**: parses each event's XML with `CotEvent.parse` and hands it to
  `ICotEventReceiver.cotEventReceived`, the path received CoT takes, so it lands on the map like any
  other. **ServerSink**: `ICommonCommoManager.broadcastCoT`, out the client's existing server
  connection with the user's own certificate and group. With no server connected, the panel says so and
  the sink drops events rather than queueing them.
- **Pacing**: one queue feeds both sinks at the configured rate (default 50/s); a slow server never
  blocks the local map.
- **Threads**: a small scheduled executor for polling and sinks; Swing updates on the event thread.

### Position

You choose a **source** in the panel:

| Source | Behaviour |
|---|---|
| Client location (default) | the TAKX client's own position (`ILocationProviderManager.getCurrentLocation()`); picks up whatever location provider TAKX is using, including TAKX's own GPS plugin if you have pointed it at gpsd |
| gpsd | the plugin connects itself to the host and port you type, shows connected / fix / no fix, and follows it. Same behaviour as the Python tool |
| Pinned spot | a latitude and longitude you type, or **set by clicking the map**; also "use map centre" |

Plus a **radius** (default 150 km). **Fallback**: if the chosen source has no fix, the pinned spot is
used when one is set (same rule as Python's `[location]`), otherwise feeds wait and the panel says why.
Each switch of source is logged and shown in the status line.

### Map picker

A **Pick on map** button arms a one-shot tool: the cursor changes, the next click on the globe sets the
pinned spot to the point under the cursor, and the tool disarms (Esc cancels). It is built on the
WorldWind window that `IGlobeDelegate.getWorldWindow()` exposes (a mouse listener plus the window's
current-position lookup). Click again whenever you have moved. The feeds re-poll straight away and the AIS
stream resubscribes to the new area.

While a pin is active the plugin draws it **on the local map only** (never sent to the server): a pin
marker (`exerciser-pin`) and a circle showing the radius, so you can see exactly what area is being
fetched. Both are removed when you clear the pin or stop. Setting the pin does not touch your own
position (`setFixedLocation` is not used).

### API keys and tokens

Three keys today: `TOMTOM_API_KEY`, `FIRMS_MAP_KEY` and `AISSTREAM_API_KEY`. (The Python tool's certificate
password is not needed; the plugin sends through TAKX's own connection.) Resolution order, per key, first hit wins:

1. **Custom value** you enter in the panel (masked, with a show/hide eye and a Clear button)
2. **Environment variable** of the same name
3. **Keys file** (same `NAME=value` format the Python tool reads and never executes, default
   `~/.bashrc.keys`, path editable in the panel). This is the answer to TAKX not seeing `~/.bashrc`.

Rules:
- A switch **"Use my custom keys instead of the environment"** makes the whole custom set win; unchecked,
  the custom value still beats the environment key by key. The panel shows, for each key, where it was
  found (custom / environment / keys file / missing) and never the value.
- Feeds that need a missing key are skipped with the reason shown, as in Python (not an error).
- **My call, please confirm:** custom keys live **in memory only by default**. A "Remember" checkbox
  saves them to a file in the plugin's own data folder with owner-only permissions (best effort on
  Windows), never into the TAKX project file, preferences exports or logs. Keys are redacted from every
  log line and error, as in Python.

### Decisions I made (please correct any you disagree with)

1. **Java 17 bytecode, JDK only.** `java.net.http.HttpClient` for polls and the built-in `WebSocket` for
   AIS (no hand-written WebSocket as in Python). JSON via a library TAKX already ships (`org.json` and
   Jackson are in the install); which one is a builder decision once class visibility is checked.
2. **Build with a script, not Gradle** (`build.sh`), packaged as `plugin.tak-feeds-<version>.jar` with a
   manifest like the installed plugins, copied to `/opt/TAKX-CIV/plugins` to test.
3. **New top-level `takx/` folder** beside `feeds/`, with its own README and CI job.
4. **The contract is tested, not just documented**: core tests read the same JSON fixtures as the Python
   tests (`feeds/python/tests/fixtures`) and assert the same UIDs, types and colours.
5. **Own gpsd client in the core**, not a dependency on TAKX's GPS plugin, so it works the same on any
   TAKX version and matches the Python tool.
6. **Same identity rules as Python**: UIDs `exerciser-<feed>-<id>`, so running both tools never duplicates.
7. **Build in slices**, each tested live in TAKX before the next:
   1. Plumbing: panel, outputs, client location, pinned spot with **map picker**, adsb and eonet.
   2. gpsd selection, the key layer (custom / environment / keys file) with its panel section, and the
      keyless weather feeds (nws, nws_obs, usgs).
   3. The keyed feeds: traffic and firms.
   4. ais (WebSocket).

### Testing

- Core: unit tests on the shared fixtures, runnable with no TAKX. Run on Java 17 and 21 here.
- Adapter: `check-api.sh` against `platform-5.8.0.jar`; loads in the installed TAKX-CIV.
- Live: TAKX-CIV on this machine is the pusher, connected to the server at <tak-server-host> and the
  Windows instance is the reader. Verify (a) markers appear on the pusher's own map with Send-to-server
  off, (b) with it on, the same UIDs read back from the server's API and show on the Windows client,
  (c) a map click moves the area and the feeds follow.
- **Not testable here: Java 25 / TAKX 5.9.0.** It will be checked when a 5.9.0 build is available;
  until then the guards above are all we can offer, and the design says so rather than claiming it.

## Left to the builder

- Class-loading setup so the plugin sees `org.json` or Jackson (`@LibraryDependency` as the installed
  plugins use).
- Which `CoTSendMethod` makes `broadcastCoT` reach the TAK Server and not only LAN peers.
- Whether `ICotEventReceiver` is injectable by plugins as its annotations suggest; otherwise register an
  importer.
- The exact mouse-listener hookup on the WorldWindow, including not breaking normal map dragging.
- Panel layout and icon.

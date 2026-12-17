# tak-feeds for TAKX

A TAKX desktop plugin that puts live public data on your map and/or sends it to your TAK Server, so a
second client sees it. It is the TAKX counterpart of the Python/Docker tool in [`../feeds`](../feeds).

This version has eight feeds. Five need no API key: **aircraft** (adsb.lol), **earthquakes** (USGS), **weather
alerts** and **current conditions** (US National Weather Service) and **natural events** (NASA EONET: wildfires,
storms, volcanoes). Three need a free key: **traffic** (TomTom: crashes, closures, jams,
roadworks), **firms** (NASA FIRMS satellite fire hotspots) and **ais** (live ships from aisstream.io). Design: [`docs/superpowers/specs/2026-12-14-takx-plugin-design.md`](../docs/superpowers/specs/2026-12-14-takx-plugin-design.md).

## What you need

- **TAKX-CIV 5.8.0** (from [tak.gov](https://tak.gov), free account), installed and started at least once.
  5.9.0 has not been tried.
- **A Linux machine to build on**, with a **JDK 17 or newer** (TAKX's own bundled Java has no compiler), `git`,
  `curl` and `unzip`. On Debian or Ubuntu: `sudo apt install openjdk-17-jdk git curl unzip`.
- To build the plugin, that machine also needs a TAKX install to compile against.

## Build and install

```bash
git clone https://github.com/tranzmatt/tak-server-exerciser.git
cd tak-server-exerciser/takx
./build.sh jar                                  # builds against /opt/TAKX-CIV
# TAKX somewhere else:  ./build.sh jar --platform /path/to/TAKX
```

The result is `build/plugin.tak-feeds-0.1.0.jar`. Then:

1. Close TAKX.
2. Copy the jar into the `plugins` folder inside the TAKX install, for example
   `cp build/plugin.tak-feeds-0.1.0.jar /opt/TAKX-CIV/plugins/` (put `sudo` in front if you get *permission denied*).
3. Start TAKX. Plugins are only loaded at startup.
4. Open the panel from the top menu bar: **Plugins → tak-feeds**. It docks on the right. It does not open by
   itself, and there is no toolbar button.

**TAKX on Windows:** build the jar on Linux, copy it into the `plugins` folder of the Windows TAKX install, and
restart TAKX. The same jar works on both. `build.sh` does not run on Windows.

**First run:** press **Start**. Aircraft, earthquakes, weather and natural events need no key and are already
ticked. The data is fetched around this client's location; if TAKX has none, choose *Pinned spot* under
**Position** and press **Pick on map**. A TAK Server is optional: with one connected in TAKX, the same data is
sent to your other clients.

**Updating:** `git pull`, `./build.sh jar`, then repeat steps 1 to 3. **Removing:** delete the jar from `plugins`;
your saved choices are in `~/.tak-feeds`.

| Problem | What to check |
|---|---|
| No **tak-feeds** under **Plugins** | The jar is not in the `plugins` folder of the TAKX you are running, or TAKX was not restarted. Look for `tak-feeds started` in `<TAKX>/takx.log`. |
| `ls: cannot access '.../load/platform-*.jar'` when building | `--platform` does not point at a TAKX install folder. |
| `javac: command not found` | Install a JDK, not just a Java runtime. |
| Nothing on the map after **Start** | The feed's row shows its state and last error. Also check the radius and position. |

### For developers

```bash
./build.sh test                              # core + panel tests (needs no TAKX; downloads JUnit once into .cache)
./check-api.sh [--platform DIR]              # do the TAKX methods the adapter calls still exist?
./build.sh run-dev -- --lat 27.9506 --lon -82.4572 --radius-km 60 --feeds adsb,eonet --seconds 20
                                             # poll the feeds from the command line and print the CoT, no TAKX
```

## Using the panel

- **Start / Stop**: nothing is polled or sent until you press Start.
- **Show on my map**: the data appears on this client's own map, as if it had arrived from the network.
- **Send to server**: the same data is also sent to the connected TAK Server, so other clients see it.
  Both are on by default and independent. With no server connected, the map still works.
- **Feeds** (tick the ones you want, then Start):
  - *adsb*, *usgs*, *nws*, *nws_obs* and *eonet* need no key and are ticked on a fresh install. A saved choice from
    an earlier version is left as it is, so tick the new ones yourself.
  - *usgs*: every 5 minutes, earthquakes of magnitude 2.5 and up from the past day, inside the radius. In most places
    that is usually none.
  - *nws*: every 5 minutes, active US alerts (including flood and storm warnings drawn anywhere inside the
    radius): a marker per alert and up to 6 of its zones as filled shapes coloured by
    severity. The name says until when it lasts ("... until Wed 7 PM"), and the marker stays until then. The first
    poll fetches each zone's outline and takes longer. Rest the pointer inside a filled area and a box says which
    alert it is (all of them where they overlap). This also works for areas received from the TAK Server, so a
    second TAKX needs only the plugin installed, with no feeds running. After a TAKX restart, an area answers once it
    has been drawn or received again.
  - *nws_obs*: every 10 minutes, up to 15 stations inside the radius with temperature and wind in the label; reports
    older than 3 hours are left out.
  - *nws* and *nws_obs* cover the US only; elsewhere their rows show the service's error.
  - When a server answers HTTP 429 (too many requests, which the free adsb.lol does when it is busy) the row shows
    `rate limited` and the feed waits before it asks again: as long as the server's `Retry-After` says (at most 10 minutes), or
    else twice the feed's interval, doubling with every further 429 up to 5 minutes. A good answer, **Stop**/**Start** or
    ticking the feed again starts over.
  - *traffic* needs a TomTom key, *firms* a FIRMS map key and *ais* an AISstream key. They start **unticked** (they use your own quota),
    and a box is greyed out with `needs TomTom key` / `needs FIRMS key` / `needs AISstream key` until that key is found from any source
    (typed, environment or keys file). The key is looked up at every poll, so typing it or fixing it takes effect
    within seconds, without restarting TAKX. A ticked feed whose key later goes missing shows `needs key` (not an
    error) and carries on by itself when the key comes back; you can still untick it.
  - *traffic*: every 5 minutes, within 40 km of the position, markers last 15 minutes (shorter if TomTom gives an
    end time). One request per poll at that radius, about 290 a day, inside TomTom's free allowance (about 2,500).
  - *firms*: every 30 minutes, VIIRS S-NPP and NOAA-20, the last day, nominal confidence or better, strongest
    fires first, at most 500. Two requests per poll (one per satellite source).
  - *ais*: a live stream, not a timer. When you press Start the plugin opens one WebSocket to aisstream.io and
    sends your position and key; ships appear as they transmit, within 60 km of the position, at most one update
    per ship every 15 seconds, markers last 15 minutes. Name, type, destination and size arrive in separate
    messages and are merged in. The subscription follows you when the position moves more than a quarter of the
    radius. The row shows `streaming` while connected; if the connection drops it shows the (key-free) error and
    reconnects after 2 s, then 4 s, doubling up to a minute. Every ship is sent as `a-n-S-X-M`, the type that draws
    as a ship (other types drew as plain blocks); the kind (cargo, tug, pleasure craft ...) is in the remarks. Applying, clearing or changing a key reconnects just this feed. The service has its own
    limits; one connection is used at a time.
- **Position**: where the data is fetched around. Pick one source:
  - *Client location*: follows this client's own location (whatever it uses: its GPS plugin, gpsd, a fixed point).
  - *gpsd*: the plugin connects itself to the gpsd server you type (host and port, default `127.0.0.1:2947`) and
    follows it. The line under it says `connected, no fix`, `fix`, or why it is `unreachable`. A fix older than
    60 s counts as no fix, and the plugin reconnects by itself (1 s, doubling to 30 s). Only one gpsd connection is
    open, and only while *gpsd* is the chosen source.
  - *Pinned spot*: a spot you choose, by typing latitude and longitude (press Enter) or by pressing **Pick on
    map** and clicking the globe (dragging still pans; Esc or **Cancel pick** abandons it). A pinned spot also shows
    as a marker and a radius ring on **your own map only**. **Clear** removes it and goes back to the client location.
  - If the chosen client or gpsd source has no fix, the pinned spot is used if there is one.
  - Typed values (coordinates, gpsd host and port, keys file) take effect when you press that section's **Apply**
    button (Enter in the field or leaving the field does the same). A field that is not valid turns red and nothing changes.
- **Follow item**: press it, then click any item on the map that has a position (an aircraft, a ship, another user's
  device, a marker; Esc or **Cancel follow** abandons it). The map moves to it each time it moves (between moves you can pan) and the feeds search
  around it instead of the chosen position source. Your own position marker does not move. Each feed uses the new
  place at its next poll (the *ais* subscription when the item has moved far enough), so for a fast aircraft the
  weather alerts lag behind, and alerts from where it was stay until they expire. If the item stops reporting, its
  last position is held and the panel says how long ago it was heard. **Stop following**, or choosing a position
  any other way, ends it. It is not remembered after a restart.
- **Radius**: how far around the position to look, 1 to 2000 km (default 150).
- **Feeds**: tick the ones you want; each shows its state, how many events it has sent, and its last error.
- **API keys**: the section lists TomTom, FIRMS and AISstream and says where each key was found: `custom`,
  `environment`, `keys file` or `missing`. A key is looked up in this order:
  1. a key you typed into the panel (**custom**);
  2. the environment (TAKX must have been started from a shell where it is set);
  3. a keys file (default `~/.bashrc.keys`; change the path in the panel). The file is *read*, never run, and
     only these three names are looked at: lines `NAME=value` and `export NAME=value`, with optional quotes and a
     trailing `# comment`; anything needing shell expansion (`$(...)`, backticks, `${...}`) is ignored.

  Both the environment and the file belong to the user who started TAKX, so a key set for one user is not seen by
  another. To use a different key just for TAKX, type it in the key's box and press **Apply**: the box empties at
  once and the value is shown nowhere. To check or edit what you typed, tick **Show typed keys**: the boxes then show
  the keys you typed (only those, never one from the environment or the file), editable, and stay filled after
  Apply; unticking hides them again. That choice is never saved. **Clear** forgets it, and the environment and file apply again. Tick *Use my
  custom keys instead of the environment and file* to ignore those two sources for every key.
  Typed keys are forgotten when TAKX closes **unless** you tick *Remember custom keys on this computer*. Then they
  are kept in `~/.tak-feeds/custom-keys` in your own home folder (folder `rwx------`, file `rw-------`, so other
  users cannot read it). It is not encrypted, so anyone who can read your files can read it; unticking the box
  deletes the file. Nothing is ever put under `/opt` or in TAKX's shared project data, and the plugin's own
  settings never contain a key. Key values are never shown (unless you tick Show typed keys), saved in the plugin's
  settings, or written to the log: they are masked in every error message.
- Choices are saved two ways: through TAKX when it closes normally, and in the plugin's own file
  `~/.tak-feeds/settings.json` (your home folder, readable only by you), which is written within a few seconds of
  any change. The file means your choice (client, gpsd or pinned spot, the pin, the radius and the rest) is still
  there if TAKX is killed or crashes, and it wins over TAKX's older copy. It holds no API keys or passwords; those
  are never saved or shown.

Every 60 seconds a line is written to `takx.log`: `tak-feeds: local=<n> server=<n> position=... feeds=...`.

## Same behaviour as the Python tool

The core (CoT building, all eight feeds) is plain Java and is tested against **golden files generated
by the Python tool** from the same saved API responses, so the XML is identical, byte for byte. To regenerate
them after changing the Python tool:

```
python3 tools/gen_golden.py     # rewrites core/src/test/resources/golden/*
git diff core/src/test/resources/golden
```

CI regenerates them and fails if the committed files differ, so the two tools cannot drift apart unnoticed.

## What runs in CI, and what does not

`.github/workflows/takx.yml` runs `./build.sh test` on Java 17 and 21 and the golden-file check. The **TAKX
adapter** (`plugin/` apart from the panel, overlay and click logic) and **`check-api.sh`** are *not* built in CI,
because they need a TAKX install. Run `./build.sh jar` and `./check-api.sh` yourself before releasing.
`plugin/api-calls.txt` lists the TAKX methods the adapter calls; update it whenever the adapter gains one.

## Platform notes (found on TAKX-CIV 5.8.0, Java 17)

Facts the adapter relies on, verified by loading the plugin in a real TAKX:

- **Discovery needs `@jakarta.inject.Inject` on the constructor.** Without it TAKX logs
  `WELD-001334 Unsatisfied dependencies for type TakFeedsPlugin` and never starts the plugin.
- **A plugin's panel is opened from the Plugins menu** (`Plugins → <name>`); `addComponent` alone does not show it.
- **`@AppPlugin(autoStartMode = ...)` defaults to `none`**: TAKX installs the app but never calls `start()`.
  This plugin sets `AutoStartMode.start` so the panel appears on launch; feeds only run when you press Start.
- **Constructor-injectable services** (all confirmed): `ICommonCommoManager`, `IUISpaceManager`,
  `ICotEventReceiver`, `ILocationProviderManager`, `IGlobeManager`, `ITakServerConnectionManager`.
- **Local map**: `CotEvent.parse(xml)` then `ICotEventReceiver.cotEventReceived(event)` (asynchronous; returns
  a future of `ImportResult`).
- **Send to the TAK Server**: `commo.broadcastCoT(xml, CoTSendMethod.TAK_SERVER)`. `CoTSendMethod` and
  `CommoException` are in `jcommoncommo` (`modules/jcommoncommo`), not the platform jar. Verified: an event sent
  this way was read back from the server's API.
- **Is a server connected?** `ITakServerConnectionManager.getTakServerConnections()` then `isConnected()` and
  `isEnabled()`. At plugin start the list is **empty** and `ILocationProviderManager.getCurrentLocation()` is
  **null**: TAKX connects and gets a fix a little later, so check both when you use them, never cache them.
  A provider with no fix may report exactly 0,0; `Fix.fromReceiver` treats that as no fix.
- **Map clicks**: `IGlobeManager.getPrimaryGlobeDelegate().getWorldWindow()` is a WorldWind `WorldWindow`;
  `getInputHandler().addMouseListener/addKeyListener` observe input without stopping panning, and
  `getCurrentPosition()` is the point under the pointer. `Position.getLatitude()` is declared on `LatLon`.
- **Removing a local marker**: a `t-x-d-d` event with `<link uid="..." relation="p-p" type="..."/><__forcedelete/>`
  sent to `ICotEventReceiver` removes it from the map (verified for the pin marker and radius circle).
- **Persistence**: `AAppPlugin.store()` / `restore(String)` (from `IPersist`). TAKX stopped by SIGTERM does not
  run plugin `stop()` or save, so judge persistence from a normal close.
- **Logging**: plugins use `org.slf4j.Logger`; lines appear in `<TAKX>/takx.log`.
- **Build**: compile with `-proc:none` (some jars on the TAKX classpath register annotation processors that
  break `javac`); `build.sh` does this. `minimumSupportedVersion = SupportedPlatformVersion.V3_4` loads cleanly.

## Acceptance (slice 1, TAKX-CIV 5.8.0, tested 2026-12-14)

Run against a TAK Server with TAKX as the sender and a Windows TAK client as the reader. Checked by eye on both
clients and against the `takx.log` counters.

| Check | Result |
|---|---|
| Panel opens from Plugins > tak-feeds; Start shows aircraft and natural events on the TAKX map | pass |
| The Windows client shows the same markers (same UIDs) | pass |
| **Send to server** off: Windows stops updating, TAKX continues; back on: planes correctly placed again | pass (log: local kept rising, server paused) |
| **Show on my map** off: TAKX map stops updating, server continues; back on: it catches up | pass (log: server rose faster than local) |
| **Pick on map**: pin and ring appear; feeds follow the new spot (e.g. Orlando) | pass (log: position changed to the picked spot) |
| Pin and ring are on TAKX only, never on Windows (Windows gets only the aircraft) | pass |
| **Clear** removes the pin and ring | pass |
| Drag still pans while picking; **Cancel pick** abandons it | pass |
| **Stop**: no new events, markers already shown stay | pass (log: counters frozen) |
| Radius and pinned spot are restored after a normal close and reopen | pass |
| No stack traces in `takx.log` from this plugin | pass |

Found and fixed during acceptance: the radius box was clipped off the narrow docked panel; it now has its own row.

**Not checked:** markers disappearing after their stale time (60 s for aircraft) was not watched. TAKX 5.9.0 / Java 25
has not been tried.

**Compared with the Python tool:** one aircraft event read back from the server has the same uid format
(`exerciser-adsb-<icao>`), type (`a-n-A-C-F`), `how` (`m-g`), 60 s stale, callsign, track and remarks layout as
the Python output. The server adds a `_flow-tags_` element and re-serialises the XML (no space before `/>`); that is
the server, not the plugin. Byte-for-byte equality of what the plugin itself emits is covered by the golden tests.

## Acceptance (slice 2: gpsd and API keys, TAKX-CIV 5.8.0, tested 2026-12-15)

Checked by eye in TAKX and against `takx.log` and the network connections on the machine running TAKX.

| Check | Result |
|---|---|
| Choose **gpsd** with the test server's host and port: the line under it says `fix` and the position follows it | pass |
| Wrong port: the line says `unreachable: ConnectException...` and the position falls back to the pinned spot | pass (log: `Pinned spot ...: gpsd has no fix [gpsd ...:2948: unreachable ...]`) |
| Port back to the right one: it recovers by itself | pass (log: `gpsd ... [gpsd ...:2947: fix]`) |
| Choose **Client location**: the gpsd line goes blank and the plugin's gpsd connection closes | pass (connections to gpsd went from 2 to 1; the other is TAKX's own location plugin) |
| API keys: a key set in the environment reads `environment` | pass |
| API keys: a key only in the keys file reads `keys file` | pass |
| **Apply** buttons beside the pin, the gpsd host and port, and the keys file apply what was typed | pass |
| The panel stays compact in a tall window (the Feeds box no longer takes the spare height) | pass |
| No key value, real or dummy, in `takx.log` or TAKX's saved project data | pass (counted by comparing in a command, never printed) |
| No errors from the plugin in `takx.log` | pass (the only ERROR lines were TAKX's own: a GL shader, a location provider not yet registered, map tiles) |

**Not checked by eye:** a blank keys-file path returning to the default (covered by a unit test and by the panel
test); a keys file that is unreadable or contains a shell expansion (unit tests only); restoring a saved gpsd
choice after a normal close and reopen (unit tests only); TAKX 5.9.0 / Java 25.

Found and fixed during this acceptance: pressing Enter in a field was the only way to apply it, so each now has an
**Apply** button; and the Feeds box took most of a tall panel's height.

### Acceptance (slice 2, custom keys and saved settings, 2026-12-15)

Dummy key values only. File checks compared names, permissions and lengths, never values.

| Check | Result |
|---|---|
| A key typed in a box and **Apply**'d empties the box and the row reads `custom`; **Clear** brings back `environment` | pass |
| *Use my custom keys instead…* makes every untyped key read `missing` | pass |
| Remember off: no `~/.tak-feeds/custom-keys` is created | pass |
| Remember on: the file is `rw-------` in a `rwx------` folder, holds only the typed keys as `NAME=value`, and no value is in `takx.log`, `settings.json` or TAKX's project data | pass |
| After a hard kill and restart, remembered keys come back (`2 remembered key(s) loaded`) | pass |
| Unticking Remember deletes the file | pass |
| **Show typed keys** shows only the keys you typed (editable, stays filled after Apply) and hides them again when unticked | pass |
| gpsd chosen, TAKX killed (not closed) and restarted: gpsd is still selected | pass (this failed before the plugin kept its own `~/.tak-feeds/settings.json`) |

## Acceptance (slice 3: traffic and fires, TAKX-CIV 5.8.0, tested 2026-12-15)

Checked live by running TAKX with the real keys in the environment and the keys file.

- Keyed feeds start unticked. Their boxes are switchable when a key is found (TomTom: keys file, FIRMS and AISstream: environment) and grey with `needs TomTom key` / `needs FIRMS key` when it is not. Ticked, with a position and **Start**, traffic incidents appeared on the TAKX map; the log showed traffic sending hundreds of events per poll.
- Fires polled cleanly. At the gpsd position (Tampa area) the count was 0 in December, which is a true empty answer, not an error. The user saw fire markers with a fire-active position.
- A deliberately wrong FIRMS key typed in the custom box gave an error on the firms row and the error text did not contain the key. Clearing it brought the row back to ok.
- Found live: a changed key only took effect at the feed's next poll (30 minutes for fires), so people had to stop and start the plugin. Fixed in this slice: **Apply**, **Clear**, the custom-keys-only box and the keys-file **Apply** now poll just the feeds that use that key (`FeedController.pollFeed`). Re-checked live: Apply shows the error within seconds, Clear clears it.
- Ticked traffic and fires came back after a restart of TAKX.
- The real TomTom, FIRMS and AISstream key values occur 0 times in `takx.log`, `~/.tak-feeds/settings.json` and the TAKX project data. No plugin stack traces in the log. `~/.tak-feeds` holds only `settings.json` (owner-only).

Confirmed afterwards by the user (2026-12-15): the traffic and fire markers show on the second TAK client (Windows) through the server.

Not checked: fire markers' stale expiry was not watched; the 10-minute-plus quota behaviour of TomTom over a full day.

## Acceptance (slice 4: AIS ships, TAKX-CIV 5.8.0, tested 2026-12-15)

Checked live with the real AISstream key in the environment, a gpsd position in Tampa Bay and a TAK Server.

- Ticked `ais` with **Start**: the row shows `streaming` and ships appeared on the TAKX map within about a minute (aisstream is slow to answer, 10 to 30 seconds to connect). The log status line showed the ship event count growing.
- A wrong key typed in the custom box and **Apply** gave a masked error on the `ais` row, retrying with growing gaps. **Clear** reconnected at once, without Stop/Start. **Stop** ended the stream. The ticked `ais` came back after a restart of TAKX.
- The real AISstream key occurs 0 times in `takx.log`, the console output, `~/.tak-feeds/settings.json` and the TAKX project data. No plugin stack traces.
- Found live: **aisstream sends its messages as binary WebSocket frames.** The first build ignored them (row said `streaming`, 0 ships). The WebSocket link now reads binary frames too, with tests for split frames and split multi-byte characters.
- Found live: of the CoT ship types, only `a-n-S-X-M` (and `a-f-S-X-M`) draw as a ship in TAKX-CIV. `a-n-S-X` and `a-n-S-C-M` draw as plain blocks. Every ship is therefore sent as `a-n-S-X-M`, with the kind of ship (tug, cargo, ...) in the remarks.
- Found live: ships and aircraft are both pink in TAKX-CIV. Affiliation only changes the shape of the frame, and a `<color>` tag in the detail is ignored. Only a team `<__group>` colours a marker, and then it draws as a plain dot without the ship icon, so ships are left pink with the boat icon.

Not checked: the Windows reader for ships; the stale expiry of ship markers; the ship count over a long run (per-ship memory is not trimmed).

Checked later (2026-12-17): ATAK on Android, connected to the same TAK Server, shows the markers, draws alert areas
filled, and lets you read the alert text. It needs no plugin.

## Acceptance (slice 5: weather feeds, TAKX-CIV 5.8.0, tested 2026-12-16)

Checked on a Linux TAKX running the feeds, with a TAKX on Windows reading through the TAK Server.

- *nws_obs*: station markers labelled with temperature and wind.
- *nws*: alert markers, and alert zones drawn as filled areas.
- Resting the pointer inside a filled area shows the alert, on Linux and on Windows (which ran no feeds).
- *usgs*: with the spot pinned in Alaska, an earthquake marker on both clients.

Found during testing and fixed: alerts vanished after a minute when their expiry time had already passed; areas were
drawn unfilled; small islands used up an alert's six shapes; alert text was hard to read; a filled area did not react
to the pointer. Areas that TAKX had saved as unfilled lines stay lines until they are deleted from the map.

Not checked: **Stop** during the first *nws* load.

## Known limits

- An alert that is cancelled or replaced early stays on the map until the time it was first due to end.
- Remembered keys are a plain file readable only by you, not encrypted. There is no keychain or password vault support.
- Not tried on TAKX 5.9.0 / Java 25.
- Position follows one area; changes of less than 5% of the radius (at least 0.25 km) are ignored on purpose so
  GPS noise does not restart polling.

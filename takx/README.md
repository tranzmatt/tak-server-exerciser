# tak-feeds for TAKX

A TAKX desktop plugin that puts live public data on your map and/or sends it to your TAK Server, so a
second client sees it. It is the TAKX counterpart of the Python/Docker tool in [`../feeds`](../feeds).

Slice 1 (this version) has two feeds that need no API key: **aircraft** (adsb.lol) and **natural events**
(NASA EONET: wildfires, storms, volcanoes). Design: [`docs/superpowers/specs/2026-12-14-takx-plugin-design.md`](../docs/superpowers/specs/2026-12-14-takx-plugin-design.md).

## Requirements

- TAKX-CIV 5.8.0 (Java 17) to run it. Written to also work on 5.9.0 (Java 25), which has not been released and
  has not been tried.
- JDK 17 or newer and `curl` to build. Nothing else is downloaded except the JUnit test runner, once, into `takx/.cache`.

## Build and install

```
./build.sh test                              # core + panel tests (needs no TAKX)
./build.sh jar                               # build/plugin.tak-feeds-0.1.0.jar, built against /opt/TAKX-CIV
./build.sh jar --platform /path/to/TAKX      # build against another TAKX install
./check-api.sh [--platform DIR]              # do the TAKX methods the adapter calls still exist?
./build.sh run-dev -- --lat 27.9506 --lon -82.4572 --radius-km 60 --feeds adsb,eonet --seconds 20
                                             # poll the feeds from the command line and print the CoT, no TAKX
```

Copy the jar into `<TAKX>/plugins/` and **restart TAKX**; plugins are only loaded at startup. Then open the
panel from the top menu bar: **Plugins → tak-feeds**. It docks on the right. (It does not open by itself, and
there is no toolbar button to find.)

## Using the panel

- **Start / Stop**: nothing is polled or sent until you press Start.
- **Show on my map**: the data appears on this client's own map, as if it had arrived from the network.
- **Send to server**: the same data is also sent to the connected TAK Server, so other clients see it.
  Both are on by default and independent. With no server connected, the map still works.
- **Position**: *Client location* follows this client's own location (whatever it uses: its GPS plugin, gpsd,
  a fixed point). *Pinned spot* uses a spot you choose, by typing latitude and longitude (press Enter) or by
  pressing **Pick on map** and clicking the globe (dragging still pans; Esc or **Cancel pick** abandons it).
  A pinned spot also shows as a marker and a radius ring on **your own map only**. **Clear** removes it and
  goes back to the client location. If the client has no fix, the pinned spot is used if there is one.
- **Radius**: how far around the position to look, 1 to 2000 km (default 150).
- **Feeds**: tick the ones you want; each shows its state, how many events it has sent, and its last error.
- Choices are saved through TAKX. No API keys or passwords are ever saved or shown.

Every 60 seconds a line is written to `takx.log`: `tak-feeds: local=<n> server=<n> position=... feeds=...`.

## Same behaviour as the Python tool

The core (CoT building, the adsb and eonet feeds) is plain Java and is tested against **golden files generated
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

## Known limits (slice 1)

- Only aircraft and natural events. No gpsd selection of its own (it follows the client's location), no API-key
  settings, and none of the keyed feeds (traffic, fires, ships, weather, earthquakes) yet.
- Not tried on TAKX 5.9.0 / Java 25.
- Position follows one area; changes of less than 5% of the radius (at least 0.25 km) are ignored on purpose so
  GPS noise does not restart polling.

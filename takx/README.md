# tak-feeds for TAKX

A TAKX desktop plugin that puts live public data on your map and/or sends it to your TAK Server.
Design: `docs/superpowers/specs/2026-12-14-takx-plugin-design.md`. This README grows as the slices land.

```
./build.sh test                        # core unit tests (JDK 17+, no TAKX needed)
./build.sh jar [--platform /opt/TAKX-CIV]   # build build/plugin.tak-feeds-<version>.jar
```

Install by copying the jar into `<TAKX>/plugins` and restarting TAKX.

## Platform notes (found on TAKX-CIV 5.8.0, Java 17)

Facts the adapter relies on, verified by loading the plugin in a real TAKX:

- **Discovery needs `@jakarta.inject.Inject` on the constructor.** Without it TAKX logs
  `WELD-001334 Unsatisfied dependencies for type TakFeedsPlugin` and never starts the plugin.
- **`@AppPlugin(autoStartMode = ...)` defaults to `none`**: TAKX installs the app but never calls
  `start()`. This plugin sets `AutoStartMode.start` so the panel appears on launch; feeds only run
  when the user presses Start.
- **Constructor-injectable services** (all confirmed): `ICommonCommoManager`, `IUISpaceManager`,
  `ICotEventReceiver`, `ILocationProviderManager`, `IGlobeManager`, `ITakServerConnectionManager`.
- **Logging**: plugins use `org.slf4j.Logger`; lines appear in `<TAKX>/takx.log`.
- **Send to the TAK Server**: `commo.broadcastCoT(xml, com.atakmap.commoncommo.CoTSendMethod.TAK_SERVER)`.
  `CoTSendMethod` and `CommoException` are in `jcommoncommo` (`modules/jcommoncommo`), not in the platform jar.
- **Is a server connected?** `ITakServerConnectionManager.getTakServerConnections()` then
  `ITakServerConnection.isConnected()`. At plugin start the list is **empty** and
  `ILocationProviderManager.getCurrentLocation()` is **null**: TAKX connects and gets a fix a little
  later, so check both at use time, never cache them at start.
- **`minimumSupportedVersion = SupportedPlatformVersion.V3_4`** (the value the installed plugins use) loads without warning.
- **Build**: compile with `-proc:none` (some jars on the TAKX classpath register annotation processors
  that break `javac`); `build.sh` does this.

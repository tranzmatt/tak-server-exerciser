# tak-feeds for TAKX, slice 2: gpsd selection and API keys

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans (the user chose inline execution for slice 1) to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the user pick a gpsd server as the position source, and give the plugin a read-only key layer (environment, then a keys file) that shows where each key was found, with secret redaction, ready for the keyed feeds in slice 3. Typing custom keys into the panel, and remembering them, is the last task (Task 9).

**Architecture:** Everything new except the panel and plugin wiring lives in the TAKX-free `takx/core` (JDK only, `--release 17`, `-Xlint:all -Werror`): a gpsd client, a follower that starts and stops it to match the settings, a keys-file parser, a read-only key resolver and a secret redactor (the owner-only key vault arrives in Task 9). The Swing panel gets a gpsd source and an "API keys" section, tested headlessly like the rest of the panel. No new TAKX API is called, so `plugin/api-calls.txt` does not change.

**Tech Stack:** Java 17 (JDK only), Swing, JUnit 5 through `takx/build.sh test`.

**Spec:** `docs/superpowers/specs/2026-12-14-takx-plugin-design.md`, sections "Position" and "API keys and tokens". Python behaviour to match: `feeds/python/src/tak_feeds/gpsd.py`, `keys.py`, `http.py` (`redact`).

**Scope:** the user asked for gpsd selection and API keys. The weather feeds (nws, nws_obs, usgs) and the keyed feeds (traffic, firms, ais) are not in this slice. The three key names exist and resolve, but no feed reads them until slice 3. Users who need a key set it in the environment (or the keys file) before starting TAKX; custom keys typed in the panel come last, after everything else is accepted.

## Global Constraints

- Core stays plain JDK: compiled `--release 17 -Xlint:all -Werror`; no TAKX imports in `takx/core` or in the panel.
- **A key value never appears** in `Settings.toJson()`, any log line, any `FeedStatus` text, any `toString()` or exception message, or the panel (shown as source only: custom / environment / keys file / missing).
- Key resolution per key, first hit wins: environment variable, then keys file (a custom value, added in Task 9, will come first). Keys file is **parsed, never executed**; only the names asked for are read; lines needing shell expansion are ignored (same rules as `keys.py`).
- Task 9 only: custom keys live **in memory only** unless "Remember" is ticked; then they are saved to `~/.tak-feeds/custom-keys` with owner-only permissions (best effort on Windows), never into `Settings` JSON or the TAKX project.
- **Keys are per operating-system user.** TAKX installs under `/opt` and its project data under `/usr/local/TAKX/ProjectData` are shared, so nothing secret goes there: the vault folder is `~/.tak-feeds` of the user running TAKX (`user.home`), created `rwx------`, the file `rw-------`. The keys-file default `~/.bashrc.keys` and the environment are also per user, because each is resolved in that user's own process.
- gpsd follows the Python semantics: send `?WATCH={"enable":true,"json":true};`, use TPV reports with `mode >= 2`, a fix older than 60 s is no fix, reconnect with backoff 1 s doubling to 30 s.
- Every panel row fits a 300 px docked panel (existing test `everyRowFitsANarrowDockedPanel`).
- Secret scan passes before each commit (`python3 feeds/scripts/check_no_secrets.py`, runs as the pre-commit hook). Commit trailer: `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`.
- Tests use only dummy key values such as `test-key-123456`. Never read, print or log the user's real keys.

## Review Focus

- A key value leaking through `toString()`, a record, an exception message, `toJson()` or a log line (tests in Tasks 3, 4, 6).
- gpsd sends garbage, an oversized line, or nothing at all: the reader must not crash, grow without bound or hang the UI (Task 1).
- gpsd host unreachable or wrong: panel stays responsive, shows why, `close()` returns promptly even mid-connect or mid-backoff (Task 1).
- Changing host or port while running reconnects to the new one and drops the old fix (Task 2).
- Keys file missing, unreadable, or containing quotes, comments or `$(...)`: treated as missing, no crash (Task 3).
- Task 9 only: a custom value pasted with surrounding spaces or a newline is trimmed or rejected; the vault file is never readable by others, even briefly.

---

### Task 1: gpsd client

**Files:**
- Create: `takx/core/src/main/java/io/github/tranzmatt/takfeeds/core/GpsdClient.java`
- Test: `takx/core/src/test/java/io/github/tranzmatt/takfeeds/core/GpsdClientTest.java`

**Interfaces:**
- Consumes: `Fix` (`Fix.fromReceiver(lat, lon)` rejects out-of-range and exactly 0,0), `PositionSource` (`Optional<Fix> current()`), `Json.parse`.
- Produces: `public final class GpsdClient implements PositionSource, AutoCloseable` with
  `GpsdClient(String host, int port, Clock clock, Duration maxAge)`, `void start()`, `void close()`, `Optional<Fix> current()`, `Status status()`, `String lastError()` (null if none), `static Optional<Fix> parseTpv(String jsonLine)`, `enum Status { DISCONNECTED, CONNECTED, FIX }`.

- [ ] **Step 1: Write the failing tests** in `GpsdClientTest`. `parseTpv`: a TPV with `mode` 3 and lat/lon gives that `Fix`; `mode` 1 gives empty; `{"class":"VERSION"}` gives empty; `not json` gives empty; lat 95 gives empty; lat 0 and lon 0 gives empty; a TPV missing lat gives empty. Client against a fake gpsd (`ServerSocket` on 127.0.0.1, port 0, in the test): (a) it sends exactly `?WATCH={"enable":true,"json":true};` after connecting; the fake then sends a VERSION line and a TPV, and within 3 s `current()` equals the fix and `status()` is `FIX`; (b) with a controllable clock, 61 s later `current()` is empty and `status()` is `CONNECTED`; (c) when the fake closes the connection and accepts a second one, a new TPV from it is picked up (reconnect); (d) a 200 000 character line without a newline-terminated TPV before a good TPV does not stop the good one being read and does not throw; (e) a port nothing listens on gives `status()` `DISCONNECTED`, a non-null `lastError()`, and `close()` returns in under 2 s; (f) `close()` returns in under 2 s while connected and silent.
- [ ] **Step 2: Run to verify they fail**: `cd takx && ./build.sh test`. Expected: compile error, `GpsdClient` missing.
- [ ] **Step 3: Implement `GpsdClient`** in the file above. One daemon thread named `tak-feeds-gpsd`: connect with a 5 s timeout, 30 s read timeout, send the WATCH line, read lines with a hard cap of 64 KiB per line (discard the rest of an oversized line), apply `parseTpv`, remember the fix with the clock's time. Backoff 1 s doubling to 30 s, waiting in a way `close()` can interrupt; `close()` sets a flag and closes the current socket. Log connect, first fix and loss through `System.Logger` (never the whole line). `parseTpv` uses `Fix.fromReceiver`.
- [ ] **Step 4: Run to verify they pass**: `./build.sh test`. Expected: all core tests pass, no warnings.
- [ ] **Step 5: Commit**: `takx core: gpsd client`.

### Task 2: gpsd as a position source

**Files:**
- Create: `takx/core/src/main/java/io/github/tranzmatt/takfeeds/core/GpsdFollower.java`
- Modify: `PositionMode.java`, `Settings.java`, `PositionResolver.java` (all under `takx/core/src/main/java/io/github/tranzmatt/takfeeds/core/`); update the existing tests that build a `PositionResolver` or switch on `PositionMode`.
- Test: `GpsdFollowerTest.java`, additions to `SettingsTest`, `PositionResolverTest` (same test folder).

**Interfaces:**
- Consumes: `GpsdClient` (Task 1), `Settings`, `PositionSource`.
- Produces: `PositionMode.GPSD`; `Settings.gpsdHost()` (default `127.0.0.1`), `Settings.gpsdPort()` (default `2947`), `Settings.setGpsd(String host, int port)` (throws `IllegalArgumentException`, changing nothing, if host is blank, contains whitespace or is over 253 chars, or port is outside 1..65535), both in `toJson`/`fromJson`/`apply` (invalid stored values are ignored one by one). `PositionResolver(Settings, PositionSource client, PositionSource gpsd, Consumer<String> onChange)` replaces the 3-argument constructor. `GpsdFollower implements PositionSource, AutoCloseable` with `GpsdFollower(Settings settings, Clock clock)`, `Optional<Fix> current()`, `void sync()`, `String statusText()`, `void close()`.

- [ ] **Step 1: Write the failing tests.** Settings: defaults, a valid `setGpsd` round-trips through JSON, `setGpsd("", 2947)`, `setGpsd("a b", 2947)`, `setGpsd("h", 0)`, `setGpsd("h", 70000)` throw and leave the old values, `fromJson` with a bad port keeps 2947. Resolver in GPSD mode: gpsd fix is used (`describe()` starts `gpsd `), jitter under `max(0.25 km, 5%)` keeps the same `Area` like client mode, no gpsd fix with a pin gives `Pinned spot ..: gpsd has no fix`, no fix and no pin gives `No position: gpsd has no fix and no spot is pinned`, switching from CLIENT to GPSD reports `Using gpsd`. Follower (with a fake gpsd as in Task 1): in `PositionMode.GPSD` `current()` starts a client and returns its fix; `statusText()` reads `gpsd 127.0.0.1:<port>: fix` / `connected, no fix` / `unreachable: <reason>`; `setGpsd` to a second fake server and `sync()` connects to it and drops the first fix; switching the mode to CLIENT and calling `sync()` closes the client (fake sees the disconnect) and `statusText()` is empty; `close()` stops everything.
- [ ] **Step 2: Run to verify they fail**: `./build.sh test`. Expected: compile errors.
- [ ] **Step 3: Implement** the enum value, the settings fields and validation (host/port as `volatile`-free fields under the existing `synchronized` methods), the resolver's third source (GPSD mode behaves exactly like CLIENT mode with `gpsd` as the source and the messages above; anchor smoothing shared), and `GpsdFollower` (compares host, port and mode with what the running client was started with on every `sync()` and `current()`; creates `GpsdClient(host, port, clock, 60 s)`).
- [ ] **Step 4: Run to verify they pass**: `./build.sh test`. Expected: all pass.
- [ ] **Step 5: Commit**: `takx core: gpsd position source`.

### Task 3: keys file, secret redaction and where it is applied

**Files:**
- Create: `KeysFile.java`, `Secrets.java` (core folder as above)
- Modify: `FeedController.java` (`describe(Throwable)`), `JdkHttpSource.java` (the `IOException` it throws)
- Test: `KeysFileTest.java`, `SecretsTest.java`, additions to `FeedControllerTest` and `JdkHttpSourceTest`

**Interfaces:**
- Produces: `KeysFile.parse(Path file, Set<String> wanted, Consumer<String> warn): Map<String,String>` (same rules as `parse_keys_file`: `NAME=value` and `export NAME=value`, single or double quotes, trailing ` # comment` dropped, empty value skipped, `$(`, backtick, `${` or a leading `$` ignored with a warning naming the variable but never the value, unterminated quote ignored with a warning, unreadable file gives an empty map and one warning); `KeysFile.expand(String path): Path` (leading `~` becomes `user.home`). `Secrets.register(String value)` (ignored if null or under 6 chars), `Secrets.redact(String text)`: replaces every registered value with `***` and masks the value of query parameters named `key`, `api_key`, `apikey`, `token`, `access_token` (case-insensitive).

- [ ] **Step 1: Write the failing tests.** `KeysFileTest` (temp files): each rule above, plus `export TOMTOM_API_KEY="abc def" # c` gives `abc def`, a name not in `wanted` is not returned, a missing file gives an empty map and one warning, a warning text never contains the value. `SecretsTest`: a registered value is replaced in a URL path and a message, two occurrences both go, a 5-character value is not registered, `?key=abc&x=1` becomes `?key=***&x=1`, `redact(null)` is `null`. `FeedControllerTest`: a feed that throws `IOException("GET https://h/p?key=test-key-123456 failed")` leaves a `lastError` without `test-key-123456`; a sink exception message containing a registered secret is redacted. `JdkHttpSourceTest`: a registered secret in the request URL path does not appear in the message when the connection is refused.
- [ ] **Step 2: Run to verify they fail**: `./build.sh test`. Expected: compile errors, then the controller and HTTP assertions failing.
- [ ] **Step 3: Implement** both classes (`Secrets` backed by a thread-safe set; static, like the Python module), pass `Secrets.redact` over the text in `FeedController.describe` and over the messages `JdkHttpSource` builds.
- [ ] **Step 4: Run to verify they pass**: `./build.sh test`. Expected: all pass.
- [ ] **Step 5: Commit**: `takx core: keys file parser and secret redaction`.

### Task 4: read-only key resolver

**Files:**
- Create: `KeyNames.java`, `KeyResolver.java` (core folder as above)
- Modify: `Settings.java`
- Test: `KeyResolverTest.java`, additions to `SettingsTest`

**Interfaces:**
- Consumes: `KeysFile`, `Secrets`, `Settings`.
- Produces: `KeyNames.ALL` = `List.of("TOMTOM_API_KEY","FIRMS_MAP_KEY","AISSTREAM_API_KEY")`. `Settings.keysFile()` (default `~/.bashrc.keys`) and `setKeysFile(String)`, in JSON, apply and `fromJson` (a blank value restores the default). `KeyResolver(Settings settings, Function<String,String> env)` with `Optional<String> get(String name)` (registers any value it returns with `Secrets`), `Source source(String name)`, `enum Source { ENVIRONMENT, FILE, MISSING }`; an unknown name throws `IllegalArgumentException`. Order: environment, then keys file; an empty environment value counts as unset. The file is re-read only when its modification time or size changes, and changing `keysFile` takes effect immediately. No `toString` of these types contains a value.

- [ ] **Step 1: Write the failing tests.** Each source; environment beats file when both exist; blank environment value falls through to the file; a keys-file edit is picked up after the file changes; changing `setKeysFile` to another file is picked up; a missing keys file gives `MISSING` without throwing; `Settings.toJson()`, `resolver.toString()` and `source(...).toString()` never contain `test-key-123456` after it was resolved; `get` of a resolved value makes `Secrets.redact` mask it; JSON round trip of `keysFile`.
- [ ] **Step 2: Run to verify they fail**: `./build.sh test`. Expected: compile errors.
- [ ] **Step 3: Implement** the two classes and the setting.
- [ ] **Step 4: Run to verify they pass**: `./build.sh test`. Expected: all pass.
- [ ] **Step 5: Commit**: `takx core: read-only key resolver`.

### Task 5: panel, gpsd source

**Files:**
- Modify: `takx/plugin/src/main/java/io/github/tranzmatt/takfeeds/plugin/FeedsPanel.java`
- Test: `takx/plugin/src/test/java/io/github/tranzmatt/takfeeds/plugin/FeedsPanelTest.java`

**Interfaces:**
- Consumes: `Settings.gpsdHost/gpsdPort/setGpsd`, `PositionMode.GPSD`.
- Produces: `FeedsPanel.Hooks` gains `Supplier<String> gpsdStatus` and `Runnable gpsdChanged` (called off the event thread after the mode, host or port changes, like `pinStateChanged`). Fields `gpsdMode` (`JRadioButton "gpsd"`), `gpsdHostField`, `gpsdPortField`, and a status label showing `gpsdStatus.get()` refreshed with the existing one-second tick.

- [ ] **Step 1: Write the failing tests.** Choosing the gpsd radio sets `settings.mode()` to `GPSD` and calls `gpsdChanged`; typing a valid host and port and pressing Enter calls `setGpsd` and `gpsdChanged`; an invalid port (`0`, `abc`, `70000`) turns the field red and changes nothing; `load()` from restored settings selects the gpsd radio and fills host and port; the status label shows the supplier's text; `everyRowFitsANarrowDockedPanel` still passes.
- [ ] **Step 2: Run to verify they fail**: `./build.sh test`. Expected: compile errors or missing-field failures.
- [ ] **Step 3: Implement** the three controls on their own rows in the Position section, following the existing red-field and apply-on-Enter-or-focus-lost pattern; update every `new FeedsPanel.Hooks(...)` call, including the tests.
- [ ] **Step 4: Run to verify they pass**: `./build.sh test`. Expected: all pass.
- [ ] **Step 5: Commit**: `takx plugin: choose gpsd in the panel`.

### Task 6: panel, API keys status

**Files:**
- Modify: `FeedsPanel.java`; Test: `FeedsPanelTest.java` (paths as in Task 5)

**Interfaces:**
- Consumes: `KeyResolver`, `KeyNames.ALL`, `Settings.keysFile/setKeysFile`.
- Produces: constructor `FeedsPanel(Settings, FeedController, PositionResolver, KeyResolver, Hooks)`; an "API keys" section with a text field `keysFileField` ("Keys file"), and one row per key showing its name and where it was found (`environment`, `keys file` or `missing`), refreshed with the existing tick. The section says the keys are read when TAKX starts from the environment, and never shows a value.

- [ ] **Step 1: Write the failing tests.** With a resolver whose environment has one key and whose file has another, the rows read `environment`, `keys file` and `missing` for the three names; editing the keys-file field and pressing Enter (or losing focus) calls `setKeysFile`, and the rows update on the next refresh; no component text, tooltip or accessible name in the whole panel contains `test-key-123456` (walk the tree); `everyRowFitsANarrowDockedPanel` still passes.
- [ ] **Step 2: Run to verify they fail**: `./build.sh test`. Expected: compile errors or missing-field failures.
- [ ] **Step 3: Implement** the section and update all constructor calls (plugin and tests).
- [ ] **Step 4: Run to verify they pass**: `./build.sh test`. Expected: all pass.
- [ ] **Step 5: Commit**: `takx plugin: API keys status section`.

### Task 7: plugin wiring, docs and guard

**Files:**
- Modify: `TakFeedsPlugin.java`, `takx/README.md`, `takx/build.sh` only if a new test folder needs compiling.

**Interfaces:**
- Consumes: everything above.
- Produces: the plugin builds a `GpsdFollower` and passes it to `PositionResolver`; builds `KeyResolver(settings, System::getenv)` and gives it to the panel; `Hooks.gpsdChanged` calls `follower.sync()`; `stop()` closes the follower. The 60-second log line gains the gpsd status text when GPSD mode is selected and never mentions a key.

- [ ] **Step 1: Wire it** as above.
- [ ] **Step 2: Build and guard**: `cd takx && ./build.sh test && ./build.sh jar && ./check-api.sh`. Expected: tests pass, jar built, `ok: all 30 TAKX calls`.
- [ ] **Step 3: README**: document the gpsd source, that keys come from the environment (start TAKX from a shell that has them) or the keys file (default and format), the per-user nature of both, redaction, and that no feed uses the keys until slice 3; update "Known limits".
- [ ] **Step 4: Scan and commit**: `python3 feeds/scripts/check_no_secrets.py` passes; commit `takx plugin: wire gpsd and keys status, document`.

### Task 8: live acceptance (everything above)

**Files:** none (results go in `takx/README.md` under **Acceptance**).

- [ ] **Step 1: Install the jar** (permission to copy only `plugin.tak-feeds-*.jar` into `/opt/TAKX-CIV/plugins` was given for slice 1; ask again for slice 2). Start TAKX with a dummy `TOMTOM_API_KEY=test-key-123456` in its environment, never a real key.
- [ ] **Step 2: Checklist with the user**, each pass or fail with a note: choose **gpsd** with the test server's host and port and the position follows it, the status says fix; a wrong port shows unreachable and falls back to the pin; switching back to client location stops gpsd (server sees one client fewer); the keys section shows TomTom as `environment` and the others as `missing`; pointing the keys file at a temp file holding dummy values turns them `keys file`; `grep` of `takx.log` and the saved settings for the dummy value finds nothing; no stack traces.
- [ ] **Step 3: Commit** results `takx: slice 2 acceptance results`; open a PR (do not merge).

### Task 9 (last): custom keys typed in the panel, and Remember

Done only after Task 8 is accepted. Environment and keys file already cover the need; this adds an override for a user who cannot set the environment.

**Files:**
- Create: `KeyVault.java`; Modify: `KeyResolver.java`, `Settings.java`, `FeedsPanel.java`, `TakFeedsPlugin.java`, `takx/README.md`
- Test: `KeyVaultTest.java`, additions to `KeyResolverTest`, `SettingsTest`, `FeedsPanelTest`

**Interfaces:**
- Consumes: Tasks 3, 4 and 6.
- Produces: `KeyResolver.Source.CUSTOM` (first in order); `void setCustom(String name, String value)` (trims; blank clears; a value containing a line break throws `IllegalArgumentException` without echoing it; unknown name throws), `void clearCustom(String name)`, `Map<String,String> customValues()` (a copy, for the vault only). `Settings.customKeysOnly()` (default false, only the custom value counts) and `Settings.rememberKeys()` (default false), both in JSON, never a value. `KeyVault(Path file)`: `save(Map<String,String>)`, `Map<String,String> load()` (known names only, missing file gives an empty map), `delete()`; folder `rwx------`, file `rw-------`, never wider even briefly (create with the permissions, write a temp file, move it into place; best effort on Windows). Panel: a masked `JPasswordField` and **Clear** per key, checkboxes "Use my custom keys instead of the environment" and "Remember custom keys on this computer"; `Hooks.keysChanged`. The plugin vault path is `~/.tak-feeds/custom-keys` of the running user.

- [ ] **Step 1: Write the failing tests.** Order custom, environment, file; `customKeysOnly` ignores the other two; `"a\nb"` rejected with a message not containing `a`; whitespace trimmed; vault round trip, `rw-------` and `rwx------` on POSIX, atomic replace, `delete()`, foreign lines ignored; typing a value and pressing Enter in the panel sets it, empties the field and shows `custom`; **Clear** restores the previous source; ticking Remember saves, unticking deletes the file; `restore()` loads the vault when Remember is on; no panel text, `toJson()` or `toString()` contains the value.
- [ ] **Step 2: Run to verify they fail**: `./build.sh test`. Expected: compile errors.
- [ ] **Step 3: Implement** it; read the password as `char[]`, zero it and clear the field straight away.
- [ ] **Step 4: Run to verify they pass**: `./build.sh test && ./build.sh jar && ./check-api.sh`. Expected: all pass.
- [ ] **Step 5: Live check with the user** (dummy value only): custom beats environment; gone after restart unless Remember is ticked; with Remember it is back and `ls -l ~/.tak-feeds/custom-keys` shows `-rw-------`; the dummy value is absent from `takx.log` and the saved settings. Record under **Acceptance**, commit `takx plugin: custom keys and remember`, push the commits to the open slice 2 PR.

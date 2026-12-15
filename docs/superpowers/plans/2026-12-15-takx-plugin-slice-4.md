# tak-feeds for TAKX, slice 4: live ships (AIS)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans (the user chose inline execution for slices 1 to 3) to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add the streaming keyed feed `ais` (aisstream.io ships) to the TAKX plugin, switchable in the panel once its key is found.

**Architecture:** A new `StreamFeed` kind in the TAKX-free `takx/core`: the controller runs one thread per enabled stream feed and owns reconnect, backoff, `NEEDS_KEY`, `WAITING_FOR_POSITION` and the masked error text; the feed only runs one session over a `WebSocketLink`. The JDK's `java.net.http.WebSocket` provides the real link; tests use a fake connector. Message handling is ported from `feeds/python/src/tak_feeds/feeds/ais.py` and checked against golden files the Python code generates.

**Tech Stack:** Java 17 (JDK only), Swing, JUnit 5 through `takx/build.sh test`; Python 3.10+ for `takx/tools/gen_golden.py`.

**Spec:** `docs/superpowers/specs/2026-12-15-takx-slice-4-design.md`, building on the slice 3 design and `docs/superpowers/specs/2026-12-14-takx-plugin-design.md`.

## Global Constraints

- Core stays plain JDK: `--release 17 -Xlint:all -Werror`; no TAKX imports in `takx/core` or in the panel.
- **A key value never appears** in a log line, a `FeedStatus` text, an exception or error message, `toString()`, saved settings or the panel. The AIS key is sent in the subscribe message body; it is registered with `Secrets` (the `KeyResolver` does this on lookup) and every error goes through the controller's `describe`.
- Defaults from Python: radius 60 km, minimum 15 s between updates per ship, stale 900 s, connect timeout 30 s, backoff 2 s doubling to 60 s, re-subscribe when an area moved more than 25 % of the radius, `FilterMessageTypes` = `PositionReport`, `StandardClassBPositionReport`, `ExtendedClassBPositionReport`, `ShipStaticData`, URL `wss://stream.aisstream.io/v0/stream`.
- Event output must equal the Python golden files byte for byte (existing `GoldenSupport.NOW`, `AdsbFeedTest.AREA`).
- A feed with a missing key is skipped, not an error, and starts by itself when the key appears. Keyed feeds start unticked.
- Every panel row fits a 300 px docked panel (test `everyRowFitsANarrowDockedPanel`).
- Secret scan passes before each commit (`python3 feeds/scripts/check_no_secrets.py`, the pre-commit hook). Test and golden files may hold only placeholder keys built from constants, never a literal `NAME=value` line. Commit trailer: `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`.
- Tests use only dummy key values such as `test-key-123456`. Never read, print or log the user's real keys; the live task checks names and lengths only.

## Review Focus

- The socket dies, the server answers with an `error` message, or the connect hangs: the feed shows a masked error, reconnects with backoff, and recovers without a restart (Tasks 1, 3).
- Disabling, `Stop` and `pollFeed` (Apply) must end the session thread promptly, with no leaked thread or double connection (Task 1).
- Odd AIS messages: lat/lon 91/181 ("not available"), SOG 102.3, COG/heading 360 and above, missing MetaData, non-numeric MMSI, a static message before or after a position, unknown message types (Task 3).
- A position fix that moves: the subscription follows it, but jitter does not cause a re-subscribe storm (Task 3).
- A burst of messages must not flood the send queue beyond the existing cap, and the same ship is rate limited per MMSI (Task 3).

---

### Task 1: streaming feeds in the controller

**Files:**
- Create: `takx/core/src/main/java/io/github/tranzmatt/takfeeds/core/StreamFeed.java`, `StreamContext.java`
- Modify: `FeedStatus.java` (new state `STREAMING`), `ControllerOptions.java` (backoff), `FeedController.java` (all in `takx/core/src/main/java/io/github/tranzmatt/takfeeds/core/`)
- Test: `ControllerFixtures.java` (a `FakeStreamFeed`), `FeedControllerTest.java`

**Interfaces:**
- Produces: `interface StreamFeed extends Feed { void session(StreamContext ctx) throws Exception; }` with `fetch` as a default method returning `List.of()` and `defaultInterval()` a default of 60 s. `interface StreamContext { List<Area> areas(); boolean stopped(); void emit(List<CotEvent> events); void connected(); }`.
- Produces: `ControllerOptions` gains `Duration streamBackoffStart, Duration streamBackoffMax` (defaults 2 s and 60 s); the existing two-argument constructor and `defaults()` keep working.
- Produces: `FeedStatus.State.STREAMING`.

- [ ] **Step 1: Write the failing tests** in `FeedControllerTest` (backoff 20 ms to 80 ms through `ControllerOptions`): `aStreamFeedRunsItsSessionOnStartAndShowsStreamingOnceConnected`; `eventsEmittedByAStreamFeedReachTheSinksAndCountAsSent`; `aBlockedStreamFeedShowsNeedsKeyAndStartsWhenTheKeyAppears`; `aStreamFeedWaitsForAPosition`; `aFailingSessionShowsTheMaskedErrorAndReconnectsWithBackoff` (registers a secret with `Secrets.register`, the session throws an `IOException` containing it, asserts the status text has no secret and that session calls keep coming, spaced at least the backoff apart and capped); `backoffResetsAfterASessionThatConnected`; `disablingAStreamFeedEndsItsSessionAtOnce` (the fake blocks in `ctx.stopped()` polling; asserts the thread ended within 2 s); `pollFeedRestartsAStreamFeedSession`; `stoppingTheControllerEndsEveryStreamSession`; `aStreamFeedIsNeverPolledByTheTimer` (fetch never called); `enablingAStreamFeedAfterStartStartsItsSession`.
- [ ] **Step 2: Run** `cd takx && ./build.sh test`. Expected: compile errors (types missing); after adding only the types, the tests fail.
- [ ] **Step 3: Implement** `StreamFeed`, `StreamContext`, `STREAMING`, the `ControllerOptions` fields and the controller runner. One daemon thread per enabled stream feed, started by `start()` and `setFeedEnabled(true)` while running; ended by interrupt plus a `stopped` flag on disable, stop and restart. Loop: blocker present -> `NEEDS_KEY`, recheck after 2 s; empty areas -> `WAITING_FOR_POSITION`, recheck after 2 s; else call `session`; `ctx.connected()` sets `STREAMING` and resets backoff; an exception sets the masked error (`describe`) and waits the backoff (doubling to the cap) before reconnecting; a normal return while not stopped reconnects after the start backoff. `emit` goes through the existing `enqueue` and bumps `eventsSent` as the send loop does today. `pollFeed` on a stream feed restarts its thread. `FeedStatus.State.STREAMING` counts as routine in `isRoutine`.
- [ ] **Step 4: Run** the suite. Expected: all pass, none of the old tests changed.
- [ ] **Step 5: Mutation check** (no commit): make `pollFeed` ignore stream feeds, drop the secret masking, never reset the backoff; each must fail a test.
- [ ] **Step 6: Commit** `takx: stream feeds in the controller`.

### Task 2: the WebSocket link

**Files:**
- Create: `WebSocketLink.java`, `WebSocketConnector.java`, `JdkWebSocketConnector.java` (core package)
- Test: `JdkWebSocketConnectorTest.java` (a loopback server written in the test)

**Interfaces:**
- Produces: `interface WebSocketLink extends AutoCloseable { void send(String text) throws IOException; String receive(Duration timeout) throws IOException, java.util.concurrent.TimeoutException; void close(); }` and `@FunctionalInterface interface WebSocketConnector { WebSocketLink open(String url, Duration connectTimeout) throws IOException; }`. `new JdkWebSocketConnector()` implements the connector over `java.net.http.WebSocket`.

- [ ] **Step 1: Write the failing tests** against a small in-test server on `127.0.0.1` (plain `ws://`, RFC 6455 handshake with SHA-1 and the GUID, unmasked server frames): `connectsSendsAndReceivesText`; `joinsAMessageSentInFragments`; `receiveTimesOutWhenNothingArrives` (`TimeoutException` within about the timeout); `aServerCloseEndsReceiveWithAnIOException`; `connectFailureIsAnIOExceptionWithoutThrowingOtherTypes` (closed port); `aConnectTimeoutIsHonoured` (server accepts and never answers; completes within timeout + 1 s); `closeIsIdempotentAndEndsReceive`.
- [ ] **Step 2: Run.** Expected: compile failure, then test failures.
- [ ] **Step 3: Implement** `JdkWebSocketConnector`: `HttpClient.newHttpClient().newWebSocketBuilder().connectTimeout(...)`, a listener that accumulates fragments (`onText` with `last`) into a `LinkedBlockingQueue<Object>` holding strings and one terminal error or close marker; `receive` polls the queue; map every failure (`CompletionException`, `WebSocketHandshakeException`, etc.) to `IOException` with the original message and cause; `send` waits for the returned future with a 10 s limit; `onPing` handled by default.
- [ ] **Step 4: Run** the suite. Expected: pass. Run it 5 times (`for i in 1 2 3 4 5`) to rule out flakiness.
- [ ] **Step 5: Commit** `takx: JDK WebSocket link`.

### Task 3: the AIS feed

**Files:**
- Create: `takx/core/src/main/java/io/github/tranzmatt/takfeeds/core/AisFeed.java`; fixture `feeds/python/tests/fixtures/ais.json`; golden files `takx/core/src/test/resources/golden/ais.xml`, `ais.subscribe.txt`
- Modify: `takx/tools/gen_golden_feeds.py`
- Test: `AisFeedTest.java`, a `FakeConnector`/`FakeLink` in `ControllerFixtures.java` or its own test helper

**Interfaces:**
- Consumes: `StreamFeed`, `StreamContext` (Task 1), `WebSocketConnector`, `WebSocketLink` (Task 2), `KeyLookup`, `Json`, `Geo` (bbox, haversine, `KNOTS_TO_MS` if present; add if not), `CotEvent`.
- Produces: `public final class AisFeed implements StreamFeed` with `public AisFeed(WebSocketConnector connector, FeedOptions options, KeyLookup keys)`, `static final String KEY_NAME = "AISSTREAM_API_KEY"`, `name()` = `ais`, `blocker()` = "needs an AISstream key", and package-private `Optional<CotEvent> handle(Object message, double nowSeconds)` plus `static String shipTypeName(Integer)`.

- [ ] **Step 1: Fixture and golden generator.** Write `ais.json`: a list of `{"now": seconds, "message": {...}}` covering a position report with static data merged later, a class B position, an extended class B, a ship with `NavigationalStatus` and no static data, lat 91 / lon 181, SOG 102.3 (not available), COG 360+ with a valid heading, a second report of the same MMSI 5 s later (rate limited) and again 20 s later (passes), a non-numeric MMSI, an unknown message type, and static data with name, type 70 (merchant), call sign, IMO, destination and dimensions. Extend `gen_golden_feeds.py`: set the key env name from parts (`"AISSTREAM" + "_API_" + "KEY"`) to `"golden-" + "aisstream-key"`, run the messages through Python `AisFeed.handle(msg, now)`, write `ais.xml` (one line per event, `one_line(to_xml(NOW))`), and record the subscribe message Python sends for `[AREA]` through a stub with `send_text` into `ais.subscribe.txt` (compact JSON with sorted keys). Run `python3 takx/tools/gen_golden.py` and check the files exist and re-running is stable.
- [ ] **Step 2: Write the failing tests** in `AisFeedTest`: `eventsMatchThePythonGolden`; `theSubscribeMessageMatchesThePythonGolden` (compared as parsed JSON, key as the placeholder); `blockerNamesTheMissingKey` and `blockerClearsOnceTheKeyIsFound`; `theKeyIsOnlyInTheSubscribeMessage`; `anAisErrorMessageBecomesAnExceptionWithoutTheKey` (server sends `{"error": "...key..."}`; through a real `KeyResolver` and the controller path the status has no key); `reSubscribesWhenAnAreaMovedMoreThanAQuarterOfTheRadius` and `doesNotReSubscribeForSmallMoves`; `shipTypeNamesMatchPython` (table); `staticDataSurvivesAReconnect`; `aSessionEndsWhenTheContextStops`; `unreadableMessagesAreSkipped` (not JSON, wrong shapes, missing MetaData); `theConnectTimeoutIs30Seconds`.
- [ ] **Step 3: Run.** Expected: compile failure, then failures.
- [ ] **Step 4: Implement `AisFeed`** as the design says: `session` reads the key, opens the link, sends the subscribe message, calls `ctx.connected()`, loops on `receive(2 s)` (timeout -> move check); static data and last-sent time are per-MMSI maps kept across sessions; position handling, remarks order, colours-free CoT types and `ce` 30 follow `ais.py` exactly; the link is always closed in `finally`.
- [ ] **Step 5: Run** the suite; then mutation checks (no commit): remove the rate limit, accept lat 91, drop the static merge, let the key into an error message; each must fail a test.
- [ ] **Step 6: Commit** `takx: AIS feed`.

### Task 4: registry and defaults

**Files:** Modify `Feeds.java`, `FeedOptions.java`, `KeyNames.java` (check it already has `AISSTREAM_API_KEY`), `SettingsTest`, `FeedsTest`.

**Interfaces:** `Feeds.create(String name, HttpSource http, FeedOptions options, KeyLookup keys)` stays; add `Feeds.create(String name, HttpSource http, WebSocketConnector sockets, FeedOptions options, KeyLookup keys)` (the old overloads use `new JdkWebSocketConnector()`). `Feeds.names()` = adsb, eonet, traffic, firms, ais. `Feeds.requiredKey("ais")` = `AISSTREAM_API_KEY`. `FeedOptions.defaultsFor("ais")` = interval 60 s (unused placeholder), stale 900, max 500.

- [ ] **Step 1: Write the failing tests:** `FeedsTest` (names, `create("ais", ...)` is an `AisFeed` and a `StreamFeed`, `requiredKey`), `SettingsTest` (a fresh `Settings` does not enable `ais`; a saved choice that has it keeps it).
- [ ] **Step 2: Run, implement, run.** Expected: pass.
- [ ] **Step 3: Commit** `takx: register the AIS feed`.

### Task 5: panel, plugin wiring, docs

**Files:** Modify `FeedsPanel.java`, `TakFeedsPlugin.java` (plugin package), `FeedsPanelTest.java`, `takx/README.md`.

- [ ] **Step 1: Write the failing panel tests:** a keyed stream feed (test double of `StreamFeed` named `ais` with key `AISSTREAM_API_KEY`) is greyed out with `needs AISstream key` until a key is found; state text `streaming` once connected and `needs key` while blocked; ticking it enables it in the controller and saves the choice; Apply on the AISstream key restarts just that session (`pollFeed`) and no other feed (reuse the slice 3 key-action tests' pattern); every row still fits a 300 px panel.
- [ ] **Step 2: Run** (red), then implement: the `switch` over `FeedStatus.State` gains `STREAMING` ("streaming"); `displayName("AISSTREAM_API_KEY")` is "AISstream" (check the existing label); the plugin builds feeds with `Feeds.create(name, http, new JdkWebSocketConnector(), FeedOptions.defaultsFor(name), keys)`.
- [ ] **Step 3: README:** the intro and Feeds bullet name five feeds; document AIS (key, streaming, 60 km, 15 s per ship, quota is the service's own; one connection per start); correct the slice 3 "Not checked" line (markers confirmed on the Windows reader by the user, 2026-12-15); leave an "Acceptance (slice 4)" heading for Task 6.
- [ ] **Step 4: Run** `./build.sh test`, `./build.sh jar`, `./check-api.sh` (all 30 calls ok; WebSocket is JDK, not TAKX), `python3 feeds/scripts/check_no_secrets.py`. Expected: all pass.
- [ ] **Step 5: Commit** `takx: AIS in the plugin, docs`.

### Task 6: live acceptance with the user

- [ ] **Step 1:** check key names and lengths only (never values). Build the jar, copy it into `/opt/TAKX-CIV/plugins` and restart the TAKX this session started (standing permission; wait for the old process to exit; do not remove any key variable).
- [ ] **Step 2: Ask the user to check on screen:** the `ais` box is switchable when its key reads environment or keys file, and grey with `needs AISstream key` otherwise; tick `ais` with Start and a position near water (pinned spot or gpsd): the row shows `streaming` and ships appear on the map within about a minute, and on the Windows reader with Send to server on; a deliberately wrong dummy key typed in the custom box and Applied gives a masked error quickly, with reconnect attempts at growing intervals; Clear brings it back to streaming at once; Stop ends the connection; a ticked `ais` survives a restart.
- [ ] **Step 3:** verify from files, counts only: the real AISstream key occurs 0 times in `takx.log`, `~/.tak-feeds/settings.json` and `/usr/local/TAKX/ProjectData`; no plugin stack traces; the 60 s status line shows ship events; one live connection at a time (count established connections to the aisstream host from the TAKX process with `ss`, numbers only).
- [ ] **Step 4:** write the "Acceptance (slice 4)" README section (including anything not checked), commit `takx: slice 4 acceptance results`.

### Task 7: whole-branch review, then push and PR (controller steps)

Self-review with `review-package PLAN MERGE_BASE HEAD`, at most one TDD fix pass, minors to the ledger; scan every commit for `192.168.`, `gmail`, `/home/mclark`, `ves.solutions`; push `takx-slice-4`, open the PR, wait for CI; merge only if the user asks. Final message lists every `Ruling:` line and all deferred minors, and says the review was a self-review.

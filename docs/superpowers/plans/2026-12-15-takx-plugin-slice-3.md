# tak-feeds for TAKX, slice 3: traffic and fires

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans (the user chose inline execution for slices 1 and 2) to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add the keyed feeds `traffic` (TomTom incidents) and `firms` (NASA fire hotspots) to the TAKX plugin, switchable in the panel once their key is found.

**Architecture:** The feeds live in the TAKX-free `takx/core`, ported from `feeds/python/src/tak_feeds/feeds/tomtom.py` and `firms.py` and checked against golden files the Python code generates. A feed gets a `KeyLookup` and reports `blocker()` (why it cannot run); the controller skips a blocked feed with a new state `NEEDS_KEY`. The panel greys out a keyed feed's checkbox while its key is missing.

**Tech Stack:** Java 17 (JDK only), Swing, JUnit 5 through `takx/build.sh test`; Python 3.10+ for `takx/tools/gen_golden.py`.

**Spec:** `docs/superpowers/specs/2026-12-15-takx-slice-3-design.md`, building on `docs/superpowers/specs/2026-12-14-takx-plugin-design.md` ("API keys and tokens").

## Global Constraints

- Core stays plain JDK: `--release 17 -Xlint:all -Werror`; no TAKX imports in `takx/core` or in the panel.
- **A key value never appears** in a log line, a `FeedStatus` text, an exception or error message, `toString()`, saved settings, or the panel. The TomTom key is a query parameter, the FIRMS key is in the URL path; both must be masked wherever a URL or its error text can surface.
- Defaults come from Python: traffic `FeedOptions(300 s, 900 stale, 500)`, firms `FeedOptions(1800 s, 10800 stale, 500)`. Traffic radius 40 km, tile limit 90 km; firms sources `VIIRS_SNPP_NRT`, `VIIRS_NOAA20_NRT`, 1 day, minimum confidence nominal.
- Event output must equal the Python golden files byte for byte (existing `GoldenSupport.NOW`, `AdsbFeedTest.AREA`).
- A feed with a missing key is **skipped, not an error**; it starts by itself when the key appears (no restart).
- Every panel row fits a 300 px docked panel (existing test `everyRowFitsANarrowDockedPanel`).
- Secret scan passes before each commit (`python3 feeds/scripts/check_no_secrets.py`, the pre-commit hook). Golden and test files may contain only placeholder key values built from constants, never a literal `NAME=value` line. Commit trailer: `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`.
- Tests use only dummy key values such as `test-key-123456`. Never read, print or log the user's real keys; the live task (Task 7) checks names and lengths only.

## Review Focus

- The key is typed, fixed or removed while the feed is ticked: it starts, recovers or goes to "needs a key" within seconds, with no restart and no error styling (Tasks 1, 5).
- A key value surfacing through a URL in an error, a status line or a log line, for both the query and the path form (Tasks 2, 3).
- TomTom answers with no incidents, an incident without geometry or id, or odd categories; FIRMS answers with only a header row, a rate-limit or invalid-key text instead of CSV, or a row with missing numbers: no crash, no bogus events, a readable error where one is due (Tasks 2, 3).
- A ticked feed whose key vanished can still be unticked, and an unticked one stays off until its key exists (Task 5).
- Free-tier quota: a feed that is off is never polled, and the interval defaults are not lowered (Task 4).

---

### Task 1: key lookup and the "needs a key" state

**Files:**
- Create: `takx/core/src/main/java/io/github/tranzmatt/takfeeds/core/KeyLookup.java`
- Modify: `Feed.java`, `FeedStatus.java`, `FeedController.java`, `KeyResolver.java` (all in `takx/core/src/main/java/io/github/tranzmatt/takfeeds/core/`)
- Test: `FeedControllerTest.java`, `KeyResolverTest.java`

**Interfaces:**
- Produces: `interface KeyLookup { Optional<String> get(String name); }`, implemented by `KeyResolver`.
- Produces: `Feed.blocker()` as `default Optional<String> blocker() { return Optional.empty(); }`: the reason this feed cannot poll now, empty when it can.
- Produces: `FeedStatus.State.NEEDS_KEY`. Status for a blocked feed is `new FeedStatus(NEEDS_KEY, eventsSent, <reason>, lastPoll)`; the reason goes in the `lastError` slot but NEEDS_KEY counts as routine (not an error) in `isRoutine`.

- [ ] **Step 1: Write the failing tests**
  - `FeedControllerTest.aBlockedFeedIsSkippedWithTheReasonAndNeverFetched`: a test feed whose `blocker()` returns `Optional.of("needs a test key")` and whose `fetch` counts calls; start the controller with a position; status state is `NEEDS_KEY`, `lastError` is `needs a test key`, fetch count is 0, and no sink received events.
  - `FeedControllerTest.aFeedStartsByItselfWhenItsBlockerClears`: same feed, switch the blocker to empty; within a few seconds (use the test clock/awaiting helper already in the file) fetch is called and the state leaves NEEDS_KEY. The feed's interval is longer than 2 s, so this proves the re-check, not the normal poll.
  - `FeedControllerTest.aFeedThatBecomesBlockedGoesBackToNeedsKeyWithoutAnError`: unblocked then blocked again: state `NEEDS_KEY`, listeners are notified, the status is not treated as an error (check `isRoutine` behaviour the way existing tests check IDLE).
  - `KeyResolverTest.theResolverIsAKeyLookup`: `KeyLookup l = keys;` returns the same `Optional` as `keys.get(name)` for a typed key and an environment key.
- [ ] **Step 2: Run to verify RED:** `cd takx && ./build.sh test` fails to compile (no `KeyLookup`, no `blocker`, no `NEEDS_KEY`). Expected: `cannot find symbol` errors only in the new tests.
- [ ] **Step 3: Implement.** In `pollOnce`, before reading areas, ask `fs.feed.blocker()`; if present, set `NEEDS_KEY` with the reason and call `recheckSoon(fs, ep)` exactly as the no-position branch does. Extend `isRoutine` with `NEEDS_KEY`. `KeyResolver implements KeyLookup` (its `get` already has the right signature). No other behaviour changes.
- [ ] **Step 4: Verify GREEN:** `cd takx && ./build.sh test`. Expected: 0 failures in both core and panel.
- [ ] **Step 5: Commit:** `takx core: keyed feeds can report why they cannot run`.

### Task 2: traffic feed (TomTom)

**Files:**
- Create: `takx/core/src/main/java/io/github/tranzmatt/takfeeds/core/TrafficFeed.java`, `takx/core/src/test/java/io/github/tranzmatt/takfeeds/core/TrafficFeedTest.java`
- Modify: `takx/tools/gen_golden_feeds.py`; create generated `takx/core/src/test/resources/golden/traffic.xml` and `traffic.requests.txt`

**Interfaces:**
- Consumes: `KeyLookup`, `Feed.blocker()` (Task 1); `Geo.bbox`, colour constants in `Geo`; `Feeds.getObject`, `Feeds.truthy`, `Feeds.pyStr`; `Fmt.fixed` (half-even, matches Python's `:.0f`/`:.1f`); `CotEvent.builder`.
- Produces: `public TrafficFeed(HttpSource http, FeedOptions options, KeyLookup keys)`; `name()` is `"traffic"`; `blocker()` is `Optional.of("needs a TomTom key")` when `keys.get("TOMTOM_API_KEY")` is empty; `fetch(List<Area>)` returns events.

- [ ] **Step 1: Extend the golden generator** so it also runs Python's `TomTomTrafficFeed` over the existing fixture `feeds/python/tests/fixtures/tomtom.json` with a stub whose `get_json` records requests the same way the adsb stub does, writing `traffic.xml` and `traffic.requests.txt`. Set the environment variable `TOMTOM_API_KEY` to the placeholder `golden-tomtom-key` inside the generator before constructing the feed (build the name from parts; do not write a literal assignment line in a committed file). Run `python3 takx/tools/gen_golden.py`; confirm the diff adds only the two new golden files. The fixture's only dated incident ends in 2099, so staleness is 900 s and the output is stable.
- [ ] **Step 2: Write the failing tests** in `TrafficFeedTest` (a constant `KEY = "golden-tomtom-key"` and `keys = name -> Optional.of(KEY)`):
  - `eventsMatchPythonGolden` and `requestsMatchPythonGolden`, in the style of `EonetFeedTest`. The requests file shows the real parameter order after the test helper sorts them, so the key appears as `key=golden-tomtom-key`.
  - `blockerNamesTheMissingKeyAndFetchIsNeverCalledByTheControllerPath`: with `keys = name -> Optional.empty()`, `blocker()` is `Optional.of("needs a TomTom key")`; with a key it is empty.
  - `anIncidentWithoutIdOrGeometryIsSkipped`, `aCategoryTheTableDoesNotKnowBecomesIncident`: small inline JSON through `FakeHttp`.
  - `oppositeDirectionsOfTheSameRoadworkAreMergedToTheSmallestUid` (Python `_merge_directions`: same category, same from/to set, positions equal when rounded to 2 decimals).
  - `aJamIsColouredByDelaySeverityAndOtherCategoriesByTheirTable`.
  - `endTimeShortensStalenessButNeverBelowSixtySeconds` (use an inline incident with `endTime` 5 minutes after a fixed `Clock`; the feed takes a `Clock` in a second constructor `TrafficFeed(http, options, keys, Clock)` that the 3-argument constructor fills with `Clock.systemUTC()`).
  - `theKeyNeverAppearsInAnErrorMessage`: `FakeHttp`-style source that throws `IOException("GET https://x/?key=" + KEY)`; register `KEY` with `Secrets`; the exception text produced by `FeedController.describe` (call through the controller as `FeedControllerTest` does) does not contain `KEY`.
  - `anEmptyOrMissingIncidentsListGivesNoEventsAndNoError`.
- [ ] **Step 3: Run to verify RED:** `cd takx && ./build.sh test` fails to compile (no `TrafficFeed`).
- [ ] **Step 4: Implement `TrafficFeed`** following `tomtom.py` closely: tiles from `min(area.radiusKm, 40)` split so each side is at most 90 km; one request per tile with parameters `key`, `bbox` (`%.5f,%.5f,%.5f,%.5f` = west,south,east,north), `fields` (the Python constant), `language=en-GB`, `timeValidityFilter=present`; incidents keyed by uid `exerciser-traffic-<id>`; label style `text` (`[CRASH] I-275 +7min`); middle vertex of the geometry; the remarks pieces in Python's order; direction merge using a signature map that persists across polls; result truncated to `options.maxEntities()`. Read the key with `keys.get("TOMTOM_API_KEY")` at each `fetch`; if absent throw `IOException("needs a TomTom key")` (the controller normally never reaches this because of `blocker()`).
- [ ] **Step 5: Verify GREEN:** `cd takx && ./build.sh test`.
- [ ] **Step 6: Mutation checks** (each must make a test fail, then revert): drop the direction merge; round the delay minutes half-up instead of through `Fmt.fixed`; make `fetch` put the key into a thrown message (`theKeyNeverAppearsInAnErrorMessage` must fail).
- [ ] **Step 7: Commit:** `takx core: traffic feed (TomTom) with golden files`.

### Task 3: fires feed (FIRMS)

**Files:**
- Create: `FirmsFeed.java` and `FirmsFeedTest.java` (same folders as Task 2); `feeds/python/tests/fixtures/firms.csv` (synthetic, hand-written); generated `takx/core/src/test/resources/golden/firms.xml` and `firms.requests.txt`
- Modify: `takx/tools/gen_golden_feeds.py`

**Interfaces:**
- Consumes: as Task 2, plus `Geo.RED`/`Geo.ORANGE`, `Geo.bbox`.
- Produces: `public FirmsFeed(HttpSource http, FeedOptions options, KeyLookup keys)`; `name()` is `"firms"`; `blocker()` is `Optional.of("needs a FIRMS key")` when `keys.get("FIRMS_MAP_KEY")` is empty.

- [ ] **Step 1: Create the fixture** `firms.csv`: the real FIRMS VIIRS column header (`latitude,longitude,bright_ti4,scan,track,acq_date,acq_time,satellite,instrument,confidence,version,bright_ti5,frp,daynight`), 6 hand-written rows: a high-FRP row (FRP over 50), a low-FRP one, a `l` (low confidence) row that the default filter drops, a row with a blank `frp`, a row with a non-numeric latitude (skipped), and an `acq_time` shorter than 4 digits (e.g. `5`, padded to `0005`). Invent plausible values near the golden area; no real captured data.
- [ ] **Step 2: Extend the generator.** Python's `FirmsFeed` calls `http.get_text(url)`: add a stub with `get_text` that records the request and returns the CSV, for both sources (the same body for both is fine). Placeholder key `golden-firms-key` set in the environment inside the generator without a literal assignment line. Write `firms.xml` and `firms.requests.txt`. Run `python3 takx/tools/gen_golden.py`; the diff adds only the new files.
- [ ] **Step 3: Write the failing tests** in `FirmsFeedTest`:
  - `eventsMatchPythonGolden`, `requestsMatchPythonGolden` (two requests, one per source, key in the path, bbox as `%.4f`, `/1` days).
  - `blockerNamesTheMissingKey`.
  - `strongestFiresComeFirstAndEqualOnesKeepTheirOrder`; `theSameFireFromTwoSourcesIsOneEvent` (uid de-duplication, later row replaces earlier but keeps its position).
  - `lowConfidenceIsDroppedByDefaultAndAModisPercentageIsRankedLikePython` (`confidence_rank`: `l/low`=0, `n/nominal`=1, `h/high`=2, numbers `>=80` high, `>=30` nominal, else low, unparseable nominal).
  - `aBodyThatIsNotCsvIsAnErrorThatNamesTheStartOfTheResponse` (e.g. `Invalid MAP_KEY.`): the error is thrown only when **every** request failed (Python's `ok == 0`); one failing source out of two still yields the other's events.
  - `aHeaderOnlyBodyGivesNoEventsAndNoError`.
  - `theKeyNeverAppearsInAnErrorMessage`: the failing source throws `IOException("GET https://x/area/csv/" + KEY + "/VIIRS/1")` with the key registered; the controller's status text does not contain it.
- [ ] **Step 4: Run to verify RED**, then **Step 5: implement `FirmsFeed`** following `firms.py` (CSV reader: header row, comma separated, double-quoted fields with `""` escapes, `\r\n` or `\n`; event type `b-m-p-s-m`, `how="m-g"`, colour red at FRP >= 50 else orange, callsign `Fire hotspot <frp:.0f> MW`, remarks parts in Python's order, uid `exerciser-firms-<lat:.4f>_<lon:.4f>_<acq_date>_<acq_time>_<satellite or source>`). Read the key at each `fetch`.
- [ ] **Step 6: Verify GREEN:** `cd takx && ./build.sh test`. **Step 7: Mutation checks:** fire order reversed; `confidence_rank` thresholds off by one; one failing source throws instead of being tolerated. Each fails a test, then revert.
- [ ] **Step 8: Commit:** `takx core: fires feed (NASA FIRMS) with golden files`.

### Task 4: registry, defaults and key names

**Files:**
- Modify: `Feeds.java`, `FeedOptions.java` (core); `FeedsTest.java`, `SettingsTest.java` if it lists feed names.

**Interfaces:**
- Consumes: `TrafficFeed`, `FirmsFeed`, `KeyLookup`.
- Produces: `Feeds.names()` is `List.of("adsb", "eonet", "traffic", "firms")`; `Feeds.create(String name, HttpSource http, FeedOptions options, KeyLookup keys)` (the 3-argument form stays and passes a lookup that finds nothing); `Feeds.requiredKey(String feedName)` returns the key name (`"TOMTOM_API_KEY"` for traffic, `"FIRMS_MAP_KEY"` for firms) or `null`; `FeedOptions.defaultsFor("traffic")` is `new FeedOptions(Duration.ofSeconds(300), 900, 500)` and `"firms"` is `new FeedOptions(Duration.ofSeconds(1800), 10800, 500)`.

- [ ] **Step 1: Write the failing tests** in `FeedsTest`: the names list; the two defaults; `createBuildsKeyedFeedsWithTheLookup` (a feed created with a lookup that has no key reports a blocker; with a key it does not); `requiredKeyMapsTrafficAndFiresAndNothingElse` (adsb and eonet give `null`, an unknown name throws `IllegalArgumentException`); the existing unknown-name test still passes. Update the old names assertion.
- [ ] **Step 2: RED**, **Step 3: implement**, **Step 4: GREEN** (`cd takx && ./build.sh test`; the plugin tests will not compile yet if they list feeds, so fix only what fails: the panel builds rows from `Feeds.names()`, so expect `FeedsPanelTest` to need the new rows; leave behaviour changes to Task 5).
- [ ] **Step 5: Commit:** `takx core: register traffic and fires`.

### Task 5: panel, checkboxes follow the keys

**Files:**
- Modify: `takx/plugin/src/main/java/io/github/tranzmatt/takfeeds/plugin/FeedsPanel.java`; test: `FeedsPanelTest.java`

**Interfaces:**
- Consumes: `Feeds.requiredKey(String)`, `KeyResolver.source(String)` (existing), `FeedStatus.State.NEEDS_KEY`.
- Produces: no new public API; behaviour only.

- [ ] **Step 1: Write the failing tests** (headless, using the existing `env` map and `keys` resolver in the test setup; dummy values only):
  - `aKeyedFeedIsGreyedOutWithTheMissingKeyNamedUntilTheKeyIsFound`: the traffic box is disabled and its row text says `needs TomTom key`; after `keys.setCustom("TOMTOM_API_KEY", ...)` plus the panel's key refresh, the box is enabled and the text is gone. Same for firms with the environment map.
  - `aKeylessFeedIsAlwaysSwitchable`: adsb and eonet boxes enabled with no keys at all.
  - `aTickedFeedWhoseKeyVanishedCanStillBeUntickedButNotTickedAgain`: tick traffic with a key, clear the key, refresh: box still selected and enabled; untick it; it becomes disabled again.
  - `tickingAKeyedFeedEnablesItInTheControllerAndSavesTheChoice` (`settings.enabledFeeds()` contains `traffic`, the existing `feedToggled` path).
  - `theNeedsKeyStateShowsAsWaitingForAKeyNotAsAnError`: feed status `NEEDS_KEY` with a reason renders a non-error style (same colour as `stopped`) and the reason text; status for traffic is not red.
  - the existing narrow-panel row-width test now covers the longer rows (no new test, but it must pass).
- [ ] **Step 2: RED**, **Step 3: implement.** `refreshKeys()` also calls a new `refreshFeedBoxes()`: for each feed with a required key, `box.setEnabled(box.isSelected() || source != MISSING)` and the `error` label shows `needs <display name> key` while MISSING (use the existing `displayName`). Route `NEEDS_KEY` in the status switch to a plain, non-error rendering with the reason. A key change through any path already calls `refreshKeys()`.
- [ ] **Step 4: GREEN** (`cd takx && ./build.sh test`). **Step 5: Mutation checks:** box enabled regardless of key; a selected box not enabled when its key vanished. Each fails a test, then revert.
- [ ] **Step 6: Commit:** `takx plugin: keyed feeds follow their keys in the panel`.

### Task 6: plugin wiring, docs and guard

**Files:**
- Modify: `TakFeedsPlugin.java`, `takx/README.md`, `takx/plugin/api-calls.txt` only if a new TAKX call is made (none expected).

**Interfaces:**
- Consumes: `Feeds.create(name, http, options, keys)`.

- [ ] **Step 1:** In `TakFeedsPlugin.start()` build feeds with `Feeds.create(name, http, FeedOptions.defaultsFor(name), keys)` (the field `keys` already exists). Remove the "no feed uses these keys yet" sentences from the README; document traffic and firms (what they show, the defaults, that they need a key and are greyed out until it is found, TomTom free-tier use of about 290 requests per day at the default interval, FIRMS one request per source per poll); update "Known limits" (only the weather feeds and AIS remain).
- [ ] **Step 2: Verify:** `cd takx && ./build.sh test && ./build.sh jar && ./check-api.sh` (expected: tests pass, `ok: all 30 TAKX calls`), `python3 feeds/scripts/check_no_secrets.py`.
- [ ] **Step 3: Commit:** `takx: wire traffic and fires into the plugin, document them`.

### Task 7: live acceptance with the user

**Files:**
- Modify: `takx/README.md` (a new "Acceptance (slice 3)" section)

- [ ] **Step 1: Check which keys the environment has,** names and lengths only, never values (`[ -n "$VAR" ]`, `${#VAR}`). Copy the built jar into `/opt/TAKX-CIV/plugins` and restart the TAKX that this session started (standing permission; wait for the old process to exit first, use `ps -eo cmd | grep "[j]re/bin/java -ea"`). Start it WITHOUT removing any key variable this time.
- [ ] **Step 2: Ask the user to check, on screen:** traffic and fires boxes enabled when their key reads environment or keys file; grey with "needs … key" when not (test by removing the key from the section's custom-only mode: tick *Use my custom keys instead…* and watch both grey out, untick and they return); tick traffic and fires with a position pinned, press Start: markers appear on the map and, with **Send to server** on, on the Windows reader; typing a deliberately wrong dummy FIRMS key in the custom box shows an error that does not contain the key; a ticked feed survives a hard kill and restart (it is saved in `~/.tak-feeds/settings.json`).
- [ ] **Step 3: Verify from files, counts only:** the real key values (compared in-command, never printed) occur 0 times in `takx.log`, `~/.tak-feeds/settings.json` and `/usr/local/TAKX/ProjectData`; no stack trace from the plugin; the log's 60 s line shows event counts for the new feeds.
- [ ] **Step 4:** record the results and anything not checked in the README acceptance section; commit `takx: slice 3 acceptance results`.

### Task 8: whole-branch review, then push and PR (controller steps, not a plan task to skip)

Per the executing-plans skill: self-review with `review-package`, one fix pass, then, with the user's OK for the push (already given for slices 1 and 2; ask again if anything unusual comes up), push `takx-slice-3` and open a PR. Scan every commit for private addresses and keys first. Do not merge unless asked.

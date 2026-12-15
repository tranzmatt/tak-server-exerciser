# tak-feeds for TAKX, slice 4: live ships (AIS)

Date: 2026-12-15. Approved by the user (approach A) in conversation on the same day.

## Intent
Add the `ais` feed (live ships from aisstream.io, free key in `AISSTREAM_API_KEY`) to the TAKX plugin, with the same behaviour as the Python tool's `ais.py`. Ships appear on the TAKX map, and on the server when Send to server is on.

## Goals
- Ships near the user's position (default radius 60 km, at most one update per ship per 15 s, stale after 900 s), merged with static data (name, type, call sign, IMO, destination, length), CoT type `a-n-S-C-M` for merchant types 60-89 and `a-n-S-X` for the rest, speed and course from the report.
- Same key behaviour as traffic and fires: the key is looked up when connecting; without it the feed shows "needs AISstream key" (not an error) and starts by itself when the key appears; box greyed out until a key is found; keyed feeds start unticked.
- Apply, Clear, custom-keys-only and the keys-file Apply restart just the AIS connection (re-use `FeedController.pollFeed`).
- Output checked against golden XML produced by the Python `AisFeed.handle` from a synthetic message fixture.

## Non-goals and anti-goals
- No new dependency; no change to the poll path of the other feeds; no key in any URL, log, status, error or saved file (aisstream takes the key in the subscribe message, so it is registered with `Secrets` and masked).
- Not a general streaming framework: one kind of stream feed, one WebSocket link abstraction.

## Approaches considered
- **A (chosen):** a streaming feed kind. The controller starts one thread per enabled stream feed and runs the reconnect loop; the feed only knows how to run one session.
- B (rejected): connect for ~20 s each cycle. Misses ships, hammers the service.

## Design
- Core, `StreamFeed extends Feed`: `void session(StreamContext ctx) throws Exception` runs one connection until it ends or `ctx.stopped()`. `fetch` is unused (returns an empty list) and `defaultInterval` is only a placeholder.
- `StreamContext`: `List<Area> areas()`, `boolean stopped()`, `void emit(List<CotEvent>)`, `void connected()` (state becomes STREAMING).
- Controller: starting/enabling a stream feed launches its thread; disabling, stopping or `pollFeed` (restart) interrupts it. Loop: blocker present -> NEEDS_KEY and recheck in 2 s; no areas -> WAITING_FOR_POSITION and recheck; otherwise run `session`; on failure record the masked error and reconnect with backoff 2 s doubling to 60 s; backoff resets after a session that connected. New state `STREAMING`; `eventsSent` counts emitted events.
- Link abstraction: `WebSocketLink { void send(String); String receive(Duration) throws TimeoutException, IOException; void close(); }` and `WebSocketConnector { WebSocketLink open(String url, Duration connectTimeout) throws IOException; }`. The JDK implementation wraps `java.net.http.WebSocket` (joins fragments, answers pings by the JDK). Tests use a fake connector.
- `AisFeed implements StreamFeed`: constructor `(WebSocketConnector, FeedOptions, KeyLookup)`; session: read key, connect (30 s timeout), send subscribe JSON (`APIKey`, `BoundingBoxes` as `[[s,w],[n,e]]` using `min(area radius, 60)`, `FilterMessageTypes`), then loop `receive(2 s)`: on timeout re-subscribe if an area moved more than 25 % of the radius; an `error` message throws (masked); other messages go through `handle`. Static data and last-sent maps are kept across reconnects.
- Registry: `Feeds.NAMES` gains `ais`; `requiredKey("ais")` = `AISSTREAM_API_KEY`; `Feeds.create` takes the connector (default: JDK).
- Panel: STREAMING shows as "streaming"; the note column shows the NEEDS_KEY reason as now.

## Left to the builder
Exact wording of the status text; thread names; the synthetic fixture contents (must cover position types, static merge, "not available" lat/lon 91/181, sog 102.3, rate limit, non-merchant and merchant type).

## Also in this slice
README: slice 3 acceptance now says the traffic and fire markers were confirmed on the Windows reader (user, 2026-12-15).

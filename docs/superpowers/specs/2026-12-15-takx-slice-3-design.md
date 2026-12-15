# tak-feeds for TAKX, slice 3: traffic and fires (keyed feeds)

Small design, approved by the user in conversation on 2026-12-15. It extends
`2026-12-14-takx-plugin-design.md` (see "API keys and tokens": *feeds that need a missing key are skipped with
the reason shown, as in Python*).

## Intent

Add the two feeds that need a key: **traffic** (TomTom incidents) and **firms** (NASA FIRMS fire hotspots), and
let the user switch them on and off from the panel as soon as the key is available from any source (typed,
environment or keys file).

## Goals

- `traffic` and `firms` behave like the Python feeds (`tomtom.py`, `firms.py`): same requests, same events,
  same defaults (traffic every 300 s, 900 s stale, 40 km; firms every 1800 s, 10800 s stale, VIIRS_SNPP_NRT and
  VIIRS_NOAA20_NRT, last 1 day, confidence nominal or better). Checked against golden files made by the Python code.
- The key is read at every poll, so typing, fixing or removing a key takes effect without restarting TAKX.
- A feed whose key is missing is skipped with a plain reason ("needs a TomTom key"), not shown as an error, and
  starts by itself once the key appears.
- In the panel a keyed feed's checkbox can be switched on only when its key is found; otherwise it is greyed
  out and says what is missing. A ticked feed whose key went away can still be unticked.
- A key never appears in a log line, status text, error message, URL shown anywhere, or saved file. The TomTom
  key travels in the query, the FIRMS key in the URL path; both are masked.

## Non-goals

- AIS (slice 4), weather feeds, per-feed options in the panel (radius, confidence, sources stay at defaults).
- Any change to where keys come from or are stored (slice 2).

## Approaches considered

1. **Feed asks for its key at poll time** (chosen). A small `KeyLookup` is handed to each keyed feed; the feed
   reports `blocker()` (why it cannot run, or empty) and the controller skips it with state `NEEDS_KEY`.
   Typed keys apply at once; the controller needs no key knowledge.
2. Build the feed only when the key exists. Simple, but needs rebuilding the controller when keys change.
3. Let the feed throw when the key is missing. Shows up as an error and as noisy log lines.

## Left to the builder

Class names `TrafficFeed` and `FirmsFeed`; the exact wording of reasons; CSV parsing details for FIRMS (plain
CSV with optional quotes).

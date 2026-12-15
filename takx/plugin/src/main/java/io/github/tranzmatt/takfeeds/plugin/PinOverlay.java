package io.github.tranzmatt.takfeeds.plugin;

import io.github.tranzmatt.takfeeds.core.Area;
import io.github.tranzmatt.takfeeds.core.CotEvent;
import io.github.tranzmatt.takfeeds.core.CotSink;
import io.github.tranzmatt.takfeeds.core.Geo;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;

/**
 * Shows the pinned spot and its radius on this client's own map. Given only the local sink, so it can never
 * reach the server or other clients.
 */
final class PinOverlay {
    static final String MARKER_UID = "exerciser-pin";
    static final String CIRCLE_UID = "exerciser-pin-radius";
    private static final String MARKER_TYPE = "b-m-p-s-m";
    private static final String CIRCLE_TYPE = "u-d-c-c";
    private static final double STALE_SECONDS = 24 * 3600;
    private static final System.Logger LOG = System.getLogger("tak-feeds");

    private final CotSink local;
    private final Clock clock;
    private boolean shown;

    PinOverlay(CotSink local) {
        this(local, Clock.systemUTC());
    }

    PinOverlay(CotSink local, Clock clock) {
        this.local = local;
        this.clock = clock;
    }

    /** Puts (or moves) the marker and the radius circle. Same uids each time, so this replaces, never duplicates. */
    synchronized void show(Area pin) {
        Instant now = clock.instant();
        shown = true;
        try {
            local.send(CotEvent.builder(MARKER_UID, MARKER_TYPE, pin.lat(), pin.lon())
                    .how("h-e")
                    .callsign("tak-feeds area")
                    .color(Geo.BLUE)
                    .staleSeconds(STALE_SECONDS)
                    .build().toXml(now));
            local.send(CotEvent.builder(CIRCLE_UID, CIRCLE_TYPE, pin.lat(), pin.lon())
                    .how("h-e")
                    .ellipseMeters(pin.radiusKm() * 1000.0)
                    .strokeColor(Geo.BLUE)
                    .fillColor(Geo.argb(40, 40, 120, 255))
                    .strokeWeight(2)
                    .staleSeconds(STALE_SECONDS)
                    .build().toXml(now));
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "could not show the pin on the map: {0}", e.toString());
        }
    }

    /** Takes the marker and circle off the map, if they were shown. */
    synchronized void clear() {
        if (!shown) {
            return;
        }
        shown = false;
        Instant now = clock.instant();
        try {
            local.send(delete(MARKER_UID, MARKER_TYPE).toXml(now));
            local.send(delete(CIRCLE_UID, CIRCLE_TYPE).toXml(now));
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "could not remove the pin from the map: {0}", e.toString());
        }
    }

    private CotEvent delete(String uid, String type) {
        return CotEvent.builder("exerciser-delete-" + uid + "-" + clock.millis(), "t-x-d-d", 0, 0)
                .how("h-g-i-g-o")
                .deleting(uid, type)
                .staleSeconds(60)
                .build();
    }
}

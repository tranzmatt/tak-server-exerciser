package io.github.tranzmatt.takfeeds.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.tranzmatt.takfeeds.core.Area;
import io.github.tranzmatt.takfeeds.core.CotSink;
import io.github.tranzmatt.takfeeds.core.Geo;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class PinOverlayTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private static final class Collecting implements CotSink {
        final List<String> sent = new CopyOnWriteArrayList<>();
        volatile boolean fail;

        @Override
        public String name() {
            return "local";
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public void send(String xml) throws IOException {
            if (fail) {
                throw new IOException("nope");
            }
            sent.add(xml);
        }
    }

    private final Collecting sink = new Collecting();
    private final PinOverlay overlay = new PinOverlay(sink, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void showSendsMarkerAndCircleToTheGivenSinkOnly() {
        overlay.show(new Area("pinned", 27.5, -82.5, 60));
        assertEquals(2, sink.sent.size());
        String marker = sink.sent.get(0);
        assertTrue(marker.contains("uid=\"exerciser-pin\" type=\"b-m-p-s-m\""), marker);
        assertTrue(marker.contains("callsign=\"tak-feeds area\""), marker);
        assertTrue(marker.contains("<color argb=\"" + Geo.BLUE + "\""), marker);
        assertTrue(marker.contains("lat=\"27.500000\" lon=\"-82.500000\""), marker);
        assertTrue(marker.contains("stale=\"2026-01-02T00:00:00.000Z\""), "stays for 24 h: " + marker);
        String circle = sink.sent.get(1);
        assertTrue(circle.contains("uid=\"exerciser-pin-radius\" type=\"u-d-c-c\""), circle);
        assertTrue(circle.contains("stale=\"2026-01-02T00:00:00.000Z\""), circle);
    }

    @Test
    void circleRadiusIsMetres() {
        overlay.show(new Area("pinned", 27.5, -82.5, 60));
        assertTrue(sink.sent.get(1).contains("major=\"60000.0\" minor=\"60000.0\""), sink.sent.get(1));
    }

    @Test
    void showTwiceReplacesNotDuplicates() {
        overlay.show(new Area("pinned", 27.5, -82.5, 60));
        overlay.show(new Area("pinned", 28.0, -81.0, 100));
        assertEquals(4, sink.sent.size());
        assertEquals(2, sink.sent.stream().map(x -> x.replaceAll(".*uid=\"([^\"]+)\".*", "$1")).distinct().count(),
                "the same two uids both times");
        assertTrue(sink.sent.get(3).contains("major=\"100000.0\""));
    }

    @Test
    void clearRemovesBoth() {
        overlay.show(new Area("pinned", 27.5, -82.5, 60));
        sink.sent.clear();
        overlay.clear();
        assertEquals(2, sink.sent.size());
        assertTrue(sink.sent.stream().allMatch(x -> x.contains("type=\"t-x-d-d\"") && x.contains("<__forcedelete />")), sink.sent.toString());
        assertTrue(sink.sent.stream().anyMatch(x -> x.contains("<link uid=\"exerciser-pin\" ")));
        assertTrue(sink.sent.stream().anyMatch(x -> x.contains("<link uid=\"exerciser-pin-radius\" ")));
    }

    @Test
    void clearWithNothingShownSendsNothing() {
        overlay.clear();
        assertTrue(sink.sent.isEmpty());
        overlay.show(new Area("pinned", 1, 2, 3));
        overlay.clear();
        sink.sent.clear();
        overlay.clear();
        assertTrue(sink.sent.isEmpty(), "already cleared");
    }

    @Test
    void aFailingSinkDoesNotThrowOutOfTheOverlay() {
        sink.fail = true;
        overlay.show(new Area("pinned", 27.5, -82.5, 60));
        overlay.clear();
    }
}

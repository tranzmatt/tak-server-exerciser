package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AreaBookTest {
    private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");

    private final AreaBook book = new AreaBook(java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC));

    /** A closed square of side 2 degrees centred on (lat, lon). */
    private static List<double[]> square(double lat, double lon) {
        return List.of(new double[] {lon - 1, lat - 1}, new double[] {lon + 1, lat - 1}, new double[] {lon + 1, lat + 1},
                new double[] {lon - 1, lat + 1}, new double[] {lon - 1, lat - 1});
    }

    private static String shape(String uid, String name, String remarks, List<double[]> ring) {
        return CotEvent.builder("exerciser-" + uid, "u-d-f", ring.get(0)[1], ring.get(0)[0])
                .callsign(name).remarks(remarks).shape(ring).staleSeconds(600).build().toXml(NOW);
    }

    @Test
    void saysWhatCoversAPoint() {
        book.note(shape("a-s0", "Frost Advisory until Thu 9 AM (zone 1)", "severity Minor\nFrost & \"cold\" <here>",
                square(30, -82)));
        assertEquals(Optional.of("Frost Advisory until Thu 9 AM\nseverity Minor\nFrost & \"cold\" <here>"),
                book.describe(30.5, -82.5, NOW));
        assertEquals(Optional.empty(), book.describe(33, -82, NOW));
    }

    @Test
    void listsEveryAlertOnceWhenTheyOverlap() {
        book.note(shape("a-s0", "Frost Advisory (zone 1)", "frost", square(30, -82)));
        book.note(shape("a-s1", "Frost Advisory (zone 2)", "frost", square(30, -82.5)));
        book.note(shape("b-s0", "Freeze Warning (zone 1)", "freeze", square(30, -82)));
        assertEquals(Optional.of("Frost Advisory\nfrost\n\nFreeze Warning\nfreeze"), book.describe(30, -82, NOW));
    }

    @Test
    void cutsALongPileShort() {
        for (int i = 0; i < 6; i++) {
            book.note(shape("u" + i, "Alert " + i, "r", square(30, -82)));
        }
        assertEquals(Optional.of("Alert 0\nr\n\nAlert 1\nr\n\nAlert 2\nr\n\n+3 more"), book.describe(30, -82, NOW));
    }

    @Test
    void theSameShapeSentAgainReplacesTheOldOne() {
        book.note(shape("a-s0", "Flood Watch", "old", square(30, -82)));
        book.note(shape("a-s0", "Flood Watch", "new", square(40, -90)));
        assertEquals(Optional.empty(), book.describe(30, -82, NOW));
        assertEquals(Optional.of("Flood Watch\nnew"), book.describe(40, -90, NOW));
    }

    @Test
    void forgetsAShapeOnceItGoesStale() {
        book.note(shape("a-s0", "Flood Watch", "r", square(30, -82)));
        assertEquals(Optional.of("Flood Watch\nr"), book.describe(30, -82, NOW.plusSeconds(599)));
        assertEquals(Optional.empty(), book.describe(30, -82, NOW.plusSeconds(600)));
        assertEquals(0, book.size());
    }

    @Test
    void ignoresThingsThatAreNotFilledAreas() {
        List<double[]> open = square(30, -82).subList(0, 4);
        book.note(shape("line", "A road", "r", open));
        book.note(CotEvent.builder("dot", "b-m-p-s-m", 30, -82).callsign("A dot").remarks("r").build().toXml(NOW));
        book.note("not xml at all u-d-f");
        assertEquals(0, book.size());
    }

    @Test
    void readsAShapeAsAnotherProgramWritesIt() {
        book.note("<?xml version='1.0' encoding='UTF-8'?>\n<event how='h-e' stale='2026-12-16T12:10:00Z' type='u-d-f'"
                + " uid='exerciser-nws-abc-s0' version='2.0'><point ce='9999999.0' hae='9999999.0' lat='30' le='9999999.0'"
                + " lon='-82'/><detail><remarks>frost</remarks><link point='29,-83,9999999.0'/><link point='29,-81'/>"
                + "<link point='31,-81'/><link point='29,-83,9999999.0'/><contact callsign='Frost Advisory (zone 1)'/>"
                + "<_flow-tags_ x='y'/></detail></event>");
        assertEquals(Optional.of("Frost Advisory\nfrost"), book.describe(29.5, -81.5, NOW));
    }

    @Test
    void leavesOtherPeoplesShapesAlone() {
        book.note(shape("x", "Mine", "r", square(30, -82)).replace("exerciser-x", "someone-elses-drawing"));
        assertEquals(0, book.size());
    }

    @Test
    void holdsNothingForMoreThanADay() {
        book.note(shape("a-s0", "Forever", "r", square(30, -82)).replaceAll("stale=\"[^\"]*\"", "stale=\"9999-01-01T00:00:00Z\""));
        assertEquals(Optional.of("Forever\nr"), book.describe(30, -82, NOW.plusSeconds(86399)));
        assertEquals(Optional.empty(), book.describe(30, -82, NOW.plusSeconds(86400)));
    }

    @Test
    void forgetsStaleShapesWithoutBeingAsked() {
        book.note(shape("a-s0", "Old", "r", square(30, -82)).replaceAll("stale=\"[^\"]*\"", "stale=\"2026-12-16T11:00:00Z\""));
        book.note(shape("b-s0", "New", "r", square(30, -82)));
        assertEquals(1, book.size());
    }

    @Test
    void keepsOnlyTheNewestShapesWhenFlooded() {
        book.note(shape("first", "First", "r", square(10, 10)));
        book.note(shape("kept", "Kept", "r", square(20, 20)));
        for (int i = 0; i < AreaBook.MAX_SHAPES - 2; i++) {
            book.note(shape("n" + i, "N", "r", square(30, -82)));
        }
        book.note(shape("kept", "Kept", "r", square(20, 20))); // sent again, so it is new again
        book.note(shape("more1", "N", "r", square(30, -82)));
        book.note(shape("more2", "N", "r", square(30, -82)));
        assertEquals(AreaBook.MAX_SHAPES, book.size());
        assertEquals(Optional.empty(), book.describe(10, 10, NOW));
        assertEquals(Optional.of("Kept\nr"), book.describe(20, 20, NOW));
    }

    @Test
    void refusesAnOutlineWithFarMorePointsThanTheFeedsSend() {
        List<double[]> ring = new java.util.ArrayList<>(square(30, -82).subList(0, 4));
        for (int i = 0; i < 300; i++) {
            ring.add(new double[] {-83, 31});
        }
        ring.add(ring.get(0));
        book.note(shape("big", "Big", "r", ring));
        assertEquals(0, book.size());
    }

    @Test
    void cutsVeryLongTextShort() {
        book.note(shape("a-s0", "Wordy", "x".repeat(5000), square(30, -82)));
        String told = book.describe(30, -82, NOW).orElseThrow();
        assertEquals(AreaBook.MAX_TEXT + 1, told.length());
        assertEquals('…', told.charAt(told.length() - 1));
    }
}

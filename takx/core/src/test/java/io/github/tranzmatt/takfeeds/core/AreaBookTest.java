package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AreaBookTest {
    private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");

    private final AreaBook book = new AreaBook();

    /** A closed square of side 2 degrees centred on (lat, lon). */
    private static List<double[]> square(double lat, double lon) {
        return List.of(new double[] {lon - 1, lat - 1}, new double[] {lon + 1, lat - 1}, new double[] {lon + 1, lat + 1},
                new double[] {lon - 1, lat + 1}, new double[] {lon - 1, lat - 1});
    }

    private static String shape(String uid, String name, String remarks, List<double[]> ring) {
        return CotEvent.builder(uid, "u-d-f", ring.get(0)[1], ring.get(0)[0])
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
}

package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class FixTest {
    @Test
    void acceptsTheWholeValidRangeIncludingEdges() {
        assertEquals(90.0, new Fix(90, 180).lat());
        assertEquals(-180.0, new Fix(-90, -180).lon());
    }

    @Test
    void rejectsOutOfRangeAndNonNumbers() {
        assertThrows(IllegalArgumentException.class, () -> new Fix(90.0001, 0));
        assertThrows(IllegalArgumentException.class, () -> new Fix(0, -180.0001));
        assertThrows(IllegalArgumentException.class, () -> new Fix(Double.NaN, 0));
        assertThrows(IllegalArgumentException.class, () -> new Fix(0, Double.POSITIVE_INFINITY));
    }

    @Test
    void aReportedFixIsUsableOnlyIfItIsARealPlace() {
        assertEquals(new Fix(27.9506, -82.4572), Fix.fromReceiver(27.9506, -82.4572).orElseThrow());
        assertTrue(Fix.fromReceiver(0.0, 0.0).isEmpty(), "exactly 0,0 is what providers report when they have no fix");
        assertTrue(Fix.fromReceiver(-0.0, 0.0).isEmpty());
        assertTrue(Fix.fromReceiver(Double.NaN, 10).isEmpty());
        assertTrue(Fix.fromReceiver(91, 10).isEmpty());
        assertTrue(Fix.fromReceiver(10, 181).isEmpty());
        assertEquals(new Fix(0.0, 12.5), Fix.fromReceiver(0.0, 12.5).orElseThrow(), "the equator alone is fine");
        assertEquals(new Fix(0.5, 0.0), Fix.fromReceiver(0.5, 0.0).orElseThrow(), "so is the prime meridian alone");
    }

    @Test
    void parseAcceptsValidText() {
        assertEquals(new Fix(27.9506, -82.4572), Fix.parse("27.9506", "-82.4572").orElseThrow());
        assertEquals(new Fix(-27.0, 82.0), Fix.parse("-27", "+82").orElseThrow());
        assertEquals(new Fix(0.5, -0.25), Fix.parse(".5", "-.25").orElseThrow());
    }

    @Test
    void parseTrimsWhitespace() {
        assertEquals(new Fix(10, 20), Fix.parse("  10 ", "\t20\n").orElseThrow());
    }

    @Test
    void parseRejectsRange() {
        assertTrue(Fix.parse("91", "10").isEmpty());
        assertTrue(Fix.parse("10", "-181").isEmpty());
    }

    @Test
    void parseRejectsText() {
        for (String bad : new String[] {"", " ", "abc", "27d", "NaN", "Infinity", "1e2", "0x10", "27,95", "27.9.5", "--5", "27 95"}) {
            assertTrue(Fix.parse(bad, "10").isEmpty(), "lat '" + bad + "'");
            assertTrue(Fix.parse("10", bad).isEmpty(), "lon '" + bad + "'");
        }
        assertTrue(Fix.parse(null, "10").isEmpty());
    }
}

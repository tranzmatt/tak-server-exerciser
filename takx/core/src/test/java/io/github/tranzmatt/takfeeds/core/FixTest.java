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
}

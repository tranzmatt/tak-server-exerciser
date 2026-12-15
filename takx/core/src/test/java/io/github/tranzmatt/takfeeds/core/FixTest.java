package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}

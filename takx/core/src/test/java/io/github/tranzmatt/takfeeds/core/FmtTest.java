package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class FmtTest {
    @Test
    void fixedMatchesPythonFormat() {
        assertEquals("0", Fmt.fixed(0.5, 0), "ties go to even, like C printf");
        assertEquals("2", Fmt.fixed(1.5, 0));
        assertEquals("2.67", Fmt.fixed(2.675, 2), "2.675 is stored just below the tie");
        assertEquals("100.5", Fmt.fixed(100.55, 1), "100.55 is stored just below the tie");
        assertEquals("-0.000", Fmt.fixed(-0.0004, 3), "sign survives rounding to zero");
        assertEquals("-0.0", Fmt.fixed(-0.0, 1));
        assertEquals("0.0", Fmt.fixed(0.0, 1));
        assertEquals("27.950600", Fmt.fixed(27.9506, 6));
        assertEquals("9999999.0", Fmt.fixed(9999999.0, 1));
    }

    @Test
    void fixedHandlesNonFiniteLikePython() {
        assertEquals("nan", Fmt.fixed(Double.NaN, 1));
        assertEquals("inf", Fmt.fixed(Double.POSITIVE_INFINITY, 1));
        assertEquals("-inf", Fmt.fixed(Double.NEGATIVE_INFINITY, 1));
    }

    @Test
    void isoTruncatesMilliseconds() {
        assertEquals("2026-01-01T00:00:00.123Z", Fmt.iso(Instant.parse("2026-01-01T00:00:00.123456Z")));
        assertEquals("2026-01-01T00:00:00.999Z", Fmt.iso(Instant.parse("2026-01-01T00:00:00.999999Z")));
        assertEquals("2026-01-01T00:00:00.000Z", Fmt.iso(Instant.parse("2026-01-01T00:00:00Z")));
    }
}

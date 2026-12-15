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

    @Test
    void pyReprMatchesPythonFloatRepr() {
        assertEquals("1560.0", Fmt.pyRepr(1560.0));
        assertEquals("15600000.0", Fmt.pyRepr(15600000.0));
        assertEquals("0.5", Fmt.pyRepr(0.5));
        assertEquals("100.0", Fmt.pyRepr(100.0));
        assertEquals("123.456", Fmt.pyRepr(123.456));
        assertEquals("0.0001", Fmt.pyRepr(0.0001));
        assertEquals("1e-05", Fmt.pyRepr(1e-5));
        assertEquals("1e+16", Fmt.pyRepr(1e16));
        assertEquals("1.5e+16", Fmt.pyRepr(1.5e16));
        assertEquals("9999999999999998.0", Fmt.pyRepr(9999999999999998.0));
        assertEquals("-0.0", Fmt.pyRepr(-0.0));
        assertEquals("-2.5", Fmt.pyRepr(-2.5));
    }
}

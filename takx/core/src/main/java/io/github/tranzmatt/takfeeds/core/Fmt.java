package io.github.tranzmatt.takfeeds.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** Number and time formatting that matches Python's {@code f"{v:.Nf}"} and the Python tool's timestamps. */
public final class Fmt {
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private Fmt() {}

    /**
     * Fixed-point text of the exact binary value, ties to even, keeping the sign of values that round to
     * zero (so {@code -0.0004} with 3 decimals is {@code -0.000}), as C printf and Python do.
     */
    public static String fixed(double v, int decimals) {
        if (Double.isNaN(v)) {
            return "nan";
        }
        if (Double.isInfinite(v)) {
            return v > 0 ? "inf" : "-inf";
        }
        String s = new BigDecimal(v).setScale(decimals, RoundingMode.HALF_EVEN).toPlainString();
        boolean negative = v < 0 || (v == 0 && 1 / v < 0);
        return negative && !s.startsWith("-") ? "-" + s : s;
    }

    /** UTC timestamp with milliseconds truncated (not rounded), e.g. {@code 2026-01-01T00:00:00.123Z}. */
    public static String iso(Instant t) {
        return ISO.format(t);
    }
}

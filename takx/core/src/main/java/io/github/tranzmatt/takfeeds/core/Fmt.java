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

    /**
     * Text of a double the way Python's {@code repr(float)} writes it: shortest round-trip digits, plain notation
     * from 1e-4 up to 1e16 with a ".0" on whole numbers, exponent form (like {@code 1e-05}) outside that range.
     */
    public static String pyRepr(double v) {
        if (Double.isNaN(v)) {
            return "nan";
        }
        if (Double.isInfinite(v)) {
            return v > 0 ? "inf" : "-inf";
        }
        if (v == 0) {
            return 1 / v < 0 ? "-0.0" : "0.0";
        }
        String sign = v < 0 ? "-" : "";
        BigDecimal bd = new BigDecimal(Double.toString(Math.abs(v))).stripTrailingZeros();
        String digits = bd.unscaledValue().toString();
        int exp10 = digits.length() - 1 - bd.scale();
        if (exp10 < -4 || exp10 >= 16) {
            String mantissa = digits.length() > 1 ? digits.charAt(0) + "." + digits.substring(1) : digits;
            int e = Math.abs(exp10);
            return sign + mantissa + "e" + (exp10 < 0 ? "-" : "+") + (e < 10 ? "0" : "") + e;
        }
        String plain = bd.toPlainString();
        return sign + (plain.contains(".") ? plain : plain + ".0");
    }

    /** UTC timestamp with milliseconds truncated (not rounded), e.g. {@code 2026-01-01T00:00:00.123Z}. */
    public static String iso(Instant t) {
        return ISO.format(t);
    }
}
